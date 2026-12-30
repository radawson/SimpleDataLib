package regalowl.simpledatalib.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import regalowl.simpledatalib.SimpleDataLib;
import regalowl.simpledatalib.TestLogger;

/**
 * Reproduces the lost-write scenario where overlapping {@code writeSync}
 * save/restore left later {@code addToQueue} updates unwritten, then verifies
 * that async updates persist and that shutdown flushes pending statements.
 */
public class TestQueuedWrites {

	@Test
	public void overlappingWriteSyncSessionsDoNotDropLaterAsyncUpdates() throws Exception {
		SimpleDataLib sdl = open("queued-writes-race");
		SQLWrite sw = sdl.getSQLManager().getSQLWrite();
		createObjectsTable(sw);
		insertObject(sw, "STONE", "default", 0, "true");
		sw.flushPendingWrites();

		runOverlappingEconomyStyleSyncWrites(sw);

		assertFalse(sw.writeSync(), "writeSync must be clear after overlapping sessions finish");

		sw.addToQueue("UPDATE hyperconomy_objects SET STOCK='100', INITIATION='false' WHERE NAME='STONE' AND ECONOMY='default'");
		waitForStock(sdl, "100.0", 2000L);
		assertEquals("false", readInitiation(sdl));

		sdl.shutDown();
	}

	@Test
	public void shutdownFlushesPendingAsyncAndSyncWrites() throws Exception {
		SimpleDataLib sdl = open("queued-writes-shutdown");
		SQLWrite sw = sdl.getSQLManager().getSQLWrite();
		createObjectsTable(sw);
		insertObject(sw, "STONE", "default", 0, "true");
		sw.flushPendingWrites();

		runOverlappingEconomyStyleSyncWrites(sw);
		sw.addToQueue("UPDATE hyperconomy_objects SET STOCK='100', INITIATION='false' WHERE NAME='STONE' AND ECONOMY='default'");

		sdl.shutDown();

		SimpleDataLib reloaded = open("queued-writes-shutdown");
		assertEquals("100.0", readStock(reloaded));
		assertEquals("false", readInitiation(reloaded));
		reloaded.shutDown();
	}

	@Test
	public void flushPendingWritesPersistsQueuedUpdatesWithoutShutdown() throws Exception {
		SimpleDataLib sdl = open("queued-writes-flush");
		SQLWrite sw = sdl.getSQLManager().getSQLWrite();
		createObjectsTable(sw);
		insertObject(sw, "STONE", "default", 0, "true");
		sw.flushPendingWrites();

		sw.addToQueue("UPDATE hyperconomy_objects SET STOCK='100', INITIATION='false' WHERE NAME='STONE' AND ECONOMY='default'");
		sw.flushPendingWrites();
		assertEquals("100.0", readStock(sdl));
		assertEquals("false", readInitiation(sdl));
		assertEquals(0, sw.getPendingWriteCount());

		sdl.shutDown();
	}

	@Test
	public void leftoverSyncQueueDrainsAfterSessionEndsWithoutExplicitFlush() throws Exception {
		SimpleDataLib sdl = open("queued-writes-leftover-sync");
		SQLWrite sw = sdl.getSQLManager().getSQLWrite();
		createObjectsTable(sw);
		insertObject(sw, "STONE", "default", 0, "true");
		sw.flushPendingWrites();

		sw.writeSync(true);
		try {
			sw.addToQueue("UPDATE hyperconomy_objects SET STOCK='100', INITIATION='false' WHERE NAME='STONE' AND ECONOMY='default'");
		} finally {
			sw.writeSync(false);
		}

		waitForStock(sdl, "100.0", 2000L);
		assertEquals("false", readInitiation(sdl));
		sdl.shutDown();
	}

	@Test
	public void concurrentFlushAndWriteTaskPersistEveryQueuedInsert() throws Exception {
		SimpleDataLib sdl = open("queued-writes-concurrent-flush");
		SQLWrite sw = sdl.getSQLManager().getSQLWrite();
		sw.writeSync(true);
		try {
			sw.addToQueue("CREATE TABLE IF NOT EXISTS hyperconomy_queue_items (NAME VARCHAR(255) PRIMARY KEY)");
			sw.writeSyncQueue();
		} finally {
			sw.writeSync(false);
		}

		final int count = 40;
		CountDownLatch start = new CountDownLatch(1);
		AtomicReference<Throwable> error = new AtomicReference<Throwable>();
		Thread writer = new Thread(() -> {
			try {
				assertTrue(start.await(5, TimeUnit.SECONDS));
				for (int i = 0; i < count; i++) {
					sw.addToQueue("INSERT INTO hyperconomy_queue_items (NAME) VALUES ('item-" + i + "')");
				}
			} catch (Throwable t) {
				error.set(t);
			}
		}, "queue-writer");
		Thread flusher = new Thread(() -> {
			try {
				assertTrue(start.await(5, TimeUnit.SECONDS));
				sw.flushPendingWrites();
				sw.flushPendingWrites();
			} catch (Throwable t) {
				error.set(t);
			}
		}, "queue-flusher");

		writer.start();
		flusher.start();
		start.countDown();
		writer.join(10000L);
		flusher.join(10000L);
		if (error.get() != null) {
			throw new RuntimeException(error.get());
		}

		sw.flushPendingWrites();
		QueryResult qr = sdl.getSQLManager().getSQLRead().select("SELECT COUNT(*) AS TOTAL FROM hyperconomy_queue_items");
		assertTrue(qr.next());
		assertEquals(count, qr.getInt("TOTAL"));
		assertEquals(0, sw.getPendingWriteCount());
		sdl.shutDown();
	}

	private static SimpleDataLib open(String name) {
		SimpleDataLib sdl = new SimpleDataLib(name);
		sdl.initialize();
		sdl.setDebug(true);
		new TestLogger(sdl);
		SQLManager sm = sdl.getSQLManager();
		sm.setWriteTaskInterval(50L);
		sm.createDatabase();
		return sdl;
	}

	private static void createObjectsTable(SQLWrite sw) {
		sw.writeSync(true);
		try {
			sw.addToQueue("CREATE TABLE IF NOT EXISTS hyperconomy_objects ("
					+ "NAME VARCHAR(255), ECONOMY VARCHAR(255), STOCK DOUBLE, INITIATION VARCHAR(16))");
			sw.writeSyncQueue();
		} finally {
			sw.writeSync(false);
		}
	}

	private static void insertObject(SQLWrite sw, String name, String economy, int stock, String initiation) {
		sw.addToQueue("INSERT INTO hyperconomy_objects (NAME, ECONOMY, STOCK, INITIATION) VALUES ('"
				+ name + "', '" + economy + "', '" + stock + "', '" + initiation + "')");
	}

	/**
	 * Two threads copy HyperConomy EconomyBuilder: enter writeSync, queue a
	 * statement, flush the sync queue, then leave writeSync in {@code finally}.
	 */
	private static void runOverlappingEconomyStyleSyncWrites(SQLWrite sw) throws Exception {
		CountDownLatch start = new CountDownLatch(1);
		AtomicReference<Throwable> error = new AtomicReference<Throwable>();

		Thread first = new Thread(() -> {
			try {
				assertTrue(start.await(5, TimeUnit.SECONDS));
				sw.writeSync(true);
				try {
					sw.addToQueue("INSERT INTO hyperconomy_objects (NAME, ECONOMY, STOCK, INITIATION) VALUES ('DIRT', 'world', '0', 'true')");
					sw.writeSyncQueue();
				} finally {
					sw.writeSync(false);
				}
			} catch (Throwable t) {
				error.set(t);
			}
		}, "economy-builder-1");

		Thread second = new Thread(() -> {
			try {
				assertTrue(start.await(5, TimeUnit.SECONDS));
				sw.writeSync(true);
				try {
					sw.addToQueue("INSERT INTO hyperconomy_objects (NAME, ECONOMY, STOCK, INITIATION) VALUES ('COBBLESTONE', 'nether', '0', 'true')");
					sw.writeSyncQueue();
				} finally {
					sw.writeSync(false);
				}
			} catch (Throwable t) {
				error.set(t);
			}
		}, "economy-builder-2");

		first.start();
		second.start();
		start.countDown();
		first.join(10000L);
		second.join(10000L);
		if (error.get() != null) {
			throw new RuntimeException(error.get());
		}
		assertFalse(first.isAlive());
		assertFalse(second.isAlive());
	}

	private static void waitForStock(SimpleDataLib sdl, String expected, long timeoutMs) throws InterruptedException {
		long deadline = System.currentTimeMillis() + timeoutMs;
		String stock = readStock(sdl);
		while (!expected.equals(stock) && System.currentTimeMillis() < deadline) {
			Thread.sleep(50L);
			stock = readStock(sdl);
		}
		assertEquals(expected, stock);
	}

	private static String readStock(SimpleDataLib sdl) {
		QueryResult qr = sdl.getSQLManager().getSQLRead()
				.select("SELECT STOCK FROM hyperconomy_objects WHERE NAME='STONE' AND ECONOMY='default'");
		assertTrue(qr.next());
		return qr.getString("STOCK");
	}

	private static String readInitiation(SimpleDataLib sdl) {
		QueryResult qr = sdl.getSQLManager().getSQLRead()
				.select("SELECT INITIATION FROM hyperconomy_objects WHERE NAME='STONE' AND ECONOMY='default'");
		assertTrue(qr.next());
		return qr.getString("INITIATION");
	}
}
