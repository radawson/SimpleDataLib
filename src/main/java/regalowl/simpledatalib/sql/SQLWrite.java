package regalowl.simpledatalib.sql;


import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;




import regalowl.simpledatalib.SimpleDataLib;
import regalowl.simpledatalib.events.LogEvent;
import regalowl.simpledatalib.events.LogLevel;
import regalowl.simpledatalib.sql.WriteResult.WriteResultType;

public class SQLWrite {

	private SimpleDataLib sdl;
	private ConnectionPool pool;
	
	private ConcurrentLinkedQueue<WriteStatement> writeQueue = new ConcurrentLinkedQueue<WriteStatement>();
	
	private AtomicBoolean logWriteErrors = new AtomicBoolean();;
    private AtomicBoolean logSQL = new AtomicBoolean();
    
	private AtomicBoolean writeActive = new AtomicBoolean();
    private ScheduledFuture<?> writeTaskFuture;
    /**
     * Serializes the background write task and {@link #flushPendingWrites()} so
     * they cannot drain {@link #writeQueue} at the same time.
     */
    private final Object drainLock = new Object();

    /**
     * Serializes synchronous write sessions so overlapping callers cannot
     * restore a stale {@code writeSync} snapshot and leave async writes stuck
     * in {@link SyncSQLWrite}. Nested sessions on the same thread are counted
     * by {@link #writeSyncDepth}.
     */
    private final ReentrantLock writeSyncLock = new ReentrantLock();
    private final AtomicInteger writeSyncDepth = new AtomicInteger();
    private SyncSQLWrite ssw;
    
    private ScheduledExecutorService scheduler;
    private final WriteTask writeTask = new WriteTask();
    private final AtomicInteger stalledDrainCycles = new AtomicInteger();
    private final AtomicInteger lastPendingWrites = new AtomicInteger();
    private static final int STALLED_DRAIN_CYCLES_BEFORE_WARNING = 4;
    
	public SQLWrite(SimpleDataLib sdl, ConnectionPool pool, long writeTaskInterval) {
		this.sdl = sdl;
		this.pool = pool;
		ssw = new SyncSQLWrite(pool, this);
		logWriteErrors.set(true);
		logSQL.set(false);
		writeActive.set(false);
		writeSyncDepth.set(0);
		
		// Use ScheduledExecutorService instead of Timer
		scheduler = new ScheduledThreadPoolExecutor(1, r -> {
			Thread t = new Thread(r, "SimpleDataLib-WriteTask");
			t.setDaemon(true);
			return t;
		});
		writeTaskFuture = scheduler.scheduleWithFixedDelay(writeTask, writeTaskInterval, writeTaskInterval, TimeUnit.MILLISECONDS);
	}
	
	

	public void addToQueue(WriteStatement statement) {
		if (statement == null) {return;}
		if (writeSync()) {
			ssw.addToQueue(statement);
		} else {
			writeQueue.add(statement);
		}
	}
	public void addWriteStatementsToQueue(List<WriteStatement> statements) {
		if (statements == null) {return;}
		for (WriteStatement statement : statements) {
			addToQueue(statement);
		}
	}
	public void addToQueue(String statement) {
		if (statement == null) {return;}
		addToQueue(new WriteStatement(statement, sdl));
	}
	public void addToQueue(List<String> statements) {
		if (statements == null) {return;}
		for (String statement : statements) {
			addToQueue(statement);
		}
	}
	public void addToQueue(String statement, ArrayList<Object> parameters) {
		if (statement == null) {return;}
		WriteStatement ws = new WriteStatement(statement, sdl);
		for (Object param:parameters) {
			ws.addParameter(param);
		}
		addToQueue(ws);
	}

	
    private class WriteTask implements Runnable {
    	private final ArrayList<WriteStatement> writeData = new ArrayList<>();
    	
    	@Override
		public void run() {
			synchronized (drainLock) {
				drainAsyncQueue();
				drainLeftoverSyncQueue();
				warnIfWritesAreNotDraining();
			}
		}

		/**
		 * Writes every statement currently in the async queue.
		 */
		private void drainAsyncQueue() {
			if (writeQueue.isEmpty()) {return;}
			writeActive.set(true);
			DatabaseConnection database = pool.getDatabaseConnection();
			if (database == null) {
				writeActive.set(false);
				sdl.getEventPublisher().fireEvent(new LogEvent("[" + sdl.getName() + "] SQL write task could not get a database connection. "
						+ writeQueue.size() + " queued statement(s) are waiting.", null, LogLevel.SEVERE));
				return;
			}
			
			try {
				writeData.clear();
				collectQueuedStatements(writeData);
				write(database);
			} finally {
				pool.returnConnection(database);
				writeActive.set(false);
			}
		}
		
		private synchronized void write(DatabaseConnection database) {
			ArrayList<WriteStatement> writeDataCopy = new ArrayList<>();
			writeDataCopy.addAll(writeData);
			WriteResult result = database.write(writeDataCopy);
			if (result.getStatus() == WriteResultType.SUCCESS && logSQL.get() && result.hasSuccessfulSQL()) {
				for (WriteStatement ws:result.getSuccessfulSQL()) {
					ws.logStatement();
				}
			} else if (result.getStatus() == WriteResultType.ERROR && logWriteErrors.get()) {
				result.getFailedStatement().writeFailed(result.getException());
				if (result.hasRemainingSQL()) {
					addWriteStatementsToQueue(result.getRemainingSQL());
				}
			} else if (result.getStatus() == WriteResultType.DISABLED) {
				addWriteStatementsToQueue(writeDataCopy);
				sdl.getEventPublisher().fireEvent(new LogEvent("[" + sdl.getName() + "] SQL writes are disabled. "
						+ writeDataCopy.size() + " statement(s) were returned to the queue.", null, LogLevel.SEVERE));
			}
			writeDataCopy.clear();
		}
		
		public synchronized ArrayList<WriteStatement> getActiveStatements() {
			return new ArrayList<>(writeData);
		}
    }

	/**
	 * Moves queued statements into {@code destination} in insertion order.
	 *
	 * @param destination collected statements
	 */
	private void collectQueuedStatements(ArrayList<WriteStatement> destination) {
		WriteStatement currentStatement;
		while ((currentStatement = writeQueue.poll()) != null) {
			destination.add(currentStatement);
		}
	}

	/**
	 * Writes leftover sync-queue statements only when no session is open.
	 * The lock is held across the write so a session cannot start mid-batch.
	 */
	private void drainLeftoverSyncQueue() {
		if (!writeSyncLock.tryLock()) {
			return;
		}
		try {
			if (writeSyncDepth.get() == 0 && ssw.getQueueSize() > 0) {
				ssw.writeQueue();
			}
		} finally {
			writeSyncLock.unlock();
		}
	}

	/**
	 * Logs a warning when queued writes stay pending across write-task cycles.
	 */
	private void warnIfWritesAreNotDraining() {
		int pending = getPendingWriteCount();
		int previous = lastPendingWrites.getAndSet(pending);
		if (pending > 0 && pending == previous) {
			int cycles = stalledDrainCycles.incrementAndGet();
			if (cycles == STALLED_DRAIN_CYCLES_BEFORE_WARNING) {
				sdl.getEventPublisher().fireEvent(new LogEvent("[" + sdl.getName() + "] Queued SQL writes are not draining. "
						+ pending + " statement(s) pending (async=" + writeQueue.size()
						+ ", sync=" + ssw.getQueueSize() + ", writeSync=" + writeSync()
						+ "). Changes may be lost if the server stops before the queue is flushed.",
						null, LogLevel.SEVERE));
			}
		} else {
			stalledDrainCycles.set(0);
		}
	}
	
	

	public int getBufferSize() {
		return writeQueue.size();
	}

	/**
	 * @return statements waiting in the async queue plus the sync queue
	 */
	public int getPendingWriteCount() {
		return writeQueue.size() + ssw.getQueueSize();
	}



	public synchronized void shutDown() {
		if (writeTaskFuture != null) {
			writeTaskFuture.cancel(false);
		}
		if (scheduler != null) {
			scheduler.shutdown();
			try {
				if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
					scheduler.shutdownNow();
				}
			} catch (InterruptedException e) {
				scheduler.shutdownNow();
				Thread.currentThread().interrupt();
			}
		}

		flushPendingWrites();
	}

	/**
	 * Writes every pending async and sync statement immediately.
	 * Waits for an in-flight write task batch, then drains both queues.
	 * Safe to call while the write task is running and during plugin disable.
	 */
	public void flushPendingWrites() {
		synchronized (drainLock) {
			if (ssw.getQueueSize() > 0) {
				ssw.writeQueue();
			}
			int passes = 0;
			while (!writeQueue.isEmpty() && passes < 32) {
				passes++;
				DatabaseConnection dbConnection = pool.getDatabaseConnection();
				if (dbConnection != null) {
					try {
						saveQueue(dbConnection);
					} finally {
						pool.returnConnection(dbConnection);
					}
				} else {
					sdl.getEventPublisher().fireEvent(new LogEvent("[" + sdl.getName() + "] Could not flush the SQL queue: no database connection. "
							+ writeQueue.size() + " statement(s) were not written.", null, LogLevel.SEVERE));
					return;
				}
			}
		}
	}

	private void saveQueue(DatabaseConnection database) {
		if (writeQueue.size() == 0) {return;}
		sdl.getEventPublisher().fireEvent(new LogEvent("[" + sdl.getName() + "]Saving the remaining SQL queue: [" + writeQueue.size() + " statements].  Please wait.", null, LogLevel.INFO));
		ArrayList<WriteStatement> writeArray = new ArrayList<WriteStatement>();
		collectQueuedStatements(writeArray);
		WriteResult result = database.write(writeArray);
		if (result.getStatus() == WriteResultType.SUCCESS) {
			if (logSQL.get() && result.hasSuccessfulSQL()) {
				for (WriteStatement ws : result.getSuccessfulSQL()) {
					ws.logStatement();
				}
			}
		} else if (result.getStatus() == WriteResultType.ERROR) {
			sdl.getEventPublisher().fireEvent(new LogEvent("[" + sdl.getName() + "]A database error occurred while shutting down.  Attempting to save remaining data... This may take longer than usual.", null, LogLevel.SEVERE));
			if (logWriteErrors.get()) result.getFailedStatement().logError(result.getException());
			if (result.hasRemainingSQL()) {
				for (WriteStatement ws : result.getRemainingSQL()) {
					ArrayList<WriteStatement> statement = new ArrayList<WriteStatement>();
					statement.add(ws);
					WriteResult r = database.write(statement);
					if (r.getStatus() == WriteResultType.SUCCESS) {
						if (logSQL.get() && r.hasSuccessfulSQL()) r.getSuccessfulSQL().get(0).logStatement();
					} else if (r.getStatus() == WriteResultType.ERROR) {
						if (logWriteErrors.get()) r.getFailedStatement().logError(r.getException());
					}
				}
			}
		}
		sdl.getEventPublisher().fireEvent(new LogEvent("[" + sdl.getName() + "]SQL queue save complete.", null, LogLevel.INFO));
	}


	
	
	public void performInsert(String table, HashMap<String, String> values) {
		addToQueue(getInsertStatement(table, values));
	}
	public void performUpdate(String table, HashMap<String, String> values, HashMap<String, String> conditions) {
		addToQueue(getUpdateStatement(table, values, conditions));
	}
	public void performDelete(String table, HashMap<String, String> conditions) {
		addToQueue(getDeleteStatement(table, conditions));
	}
	
	public WriteStatement getInsertStatement(String table, HashMap<String, String> values) {
		String statement = "INSERT INTO " + table + " (";
		for (String field:values.keySet()) {
			statement += field + ", ";
		}
		statement = statement.substring(0, statement.length() - 2);
		statement += ") VALUES (";
		for (int i=0; i<values.size(); i++) {
			statement +=  "?,";
		}
		statement = statement.substring(0, statement.length() - 1);
		statement += ")";
		WriteStatement ws = new WriteStatement(statement, sdl);
		for (String value:values.values()) {
			ws.addParameter(value);
		}
		return ws;
	}
	public WriteStatement getUpdateStatement(String table, HashMap<String, String> values, HashMap<String, String> conditions) {
		String statement = "UPDATE " + table + " SET ";
		Iterator<String> it = values.keySet().iterator();
		while (it.hasNext()) {
			statement += it.next() + " = ?, ";
		}
		statement = statement.substring(0, statement.length() - 2);
		statement += " WHERE ";
		it = conditions.keySet().iterator();
		while (it.hasNext()) {
			String field = it.next();
			statement += field + " = ? AND ";
		}
		statement = statement.substring(0, statement.length() - 5);
		WriteStatement ws = new WriteStatement(statement, sdl);
		it = values.keySet().iterator();
		while (it.hasNext()) {
			String field = it.next();
			ws.addParameter(values.get(field));
		}
		it = conditions.keySet().iterator();
		while (it.hasNext()) {
			String field = it.next();
			ws.addParameter(conditions.get(field));
		}
		return ws;
	}
	public WriteStatement getDeleteStatement(String table, HashMap<String, String> conditions) {
		String statement = "DELETE FROM " + table + " WHERE ";
		Iterator<String> it = conditions.keySet().iterator();
		while (it.hasNext()) {
			String field = it.next();
			statement += field + " = ? AND ";
		}
		statement = statement.substring(0, statement.length() - 5);
		WriteStatement ws = new WriteStatement(statement, sdl);
		
		it = conditions.keySet().iterator();
		while (it.hasNext()) {
			String field = it.next();
			ws.addParameter(conditions.get(field));
		}
		return ws;
	}
	
	
	
	
	public void setErrorLogging(boolean state) {
		logWriteErrors.set(state);
	}
	public boolean logWriteErrors() {
		return logWriteErrors.get();
	}
	public boolean writeActive() {
		return writeActive.get();
	}
	public void setLogSQL(boolean state) {
		logSQL.set(state);
	}
	public boolean logSQL() {
		return logSQL.get();
	}
	/**
	 * @return {@code true} while a synchronous write session is open
	 */
	public boolean writeSync() {
		return writeSyncDepth.get() > 0;
	}
	/**
	 * Opens or closes a synchronous write session.
	 *
	 * <p>{@code writeSync(true)} starts a session and must be paired with
	 * {@code writeSync(false)} on the same thread, typically in {@code finally}.
	 * Restoring a previously observed {@code true} value is not supported:
	 * overlapping callers used to leave the flag stuck on, which sent later
	 * {@code addToQueue} statements into the sync queue where the write task
	 * never executed them.
	 *
	 * @param state {@code true} to enter a session, {@code false} to leave one
	 */
	public void writeSync(boolean state) {
		if (state) {
			beginWriteSync();
		} else {
			endWriteSync();
		}
	}
	/**
	 * Starts a reentrant synchronous write session. Nested calls from the same
	 * thread are allowed. Other threads block until the session ends.
	 */
	public void beginWriteSync() {
		writeSyncLock.lock();
		writeSyncDepth.incrementAndGet();
	}
	/**
	 * Ends one synchronous write session started by {@link #beginWriteSync()}
	 * or {@link #writeSync(boolean)}.
	 */
	public void endWriteSync() {
		if (!writeSyncLock.isHeldByCurrentThread()) {
			return;
		}
		try {
			int depth = writeSyncDepth.decrementAndGet();
			if (depth < 0) {
				writeSyncDepth.set(0);
			}
		} finally {
			writeSyncLock.unlock();
		}
	}
	public int getSyncQueueSize() {
		return ssw.getQueueSize();
	}
	public void writeSyncQueue() {
		ssw.writeQueue();
	}
	
	/**
	 * Asynchronously writes a statement and returns a CompletableFuture with the result.
	 * This is a modern async API that can be used alongside the traditional queue-based approach.
	 * 
	 * @param statement The write statement to execute
	 * @return CompletableFuture that completes with the WriteResult
	 */
	public CompletableFuture<WriteResult> writeAsync(WriteStatement statement) {
		return CompletableFuture.supplyAsync(() -> {
			DatabaseConnection dbConnection = pool.getDatabaseConnection();
			if (dbConnection == null) {
				return new WriteResult(WriteResultType.ERROR);
			}
			try {
				List<WriteStatement> statements = new ArrayList<>();
				statements.add(statement);
				return dbConnection.write(statements);
			} finally {
				pool.returnConnection(dbConnection);
			}
		}, scheduler != null ? scheduler : java.util.concurrent.ForkJoinPool.commonPool());
	}
	
	/**
	 * Asynchronously writes multiple statements and returns a CompletableFuture with the result.
	 * 
	 * @param statements The write statements to execute
	 * @return CompletableFuture that completes with the WriteResult
	 */
	public CompletableFuture<WriteResult> writeAsync(List<WriteStatement> statements) {
		return CompletableFuture.supplyAsync(() -> {
			DatabaseConnection dbConnection = pool.getDatabaseConnection();
			if (dbConnection == null) {
				return new WriteResult(WriteResultType.ERROR);
			}
			try {
				return dbConnection.write(statements);
			} finally {
				pool.returnConnection(dbConnection);
			}
		}, scheduler != null ? scheduler : java.util.concurrent.ForkJoinPool.commonPool());
	}

}
