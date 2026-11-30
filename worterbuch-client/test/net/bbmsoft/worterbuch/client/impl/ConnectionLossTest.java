package net.bbmsoft.worterbuch.client.impl;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Assert;
import org.junit.Test;

import net.bbmsoft.worterbuch.client.error.ConnectionError;
import net.bbmsoft.worterbuch.client.error.WorterbuchException;
import net.bbmsoft.worterbuch.client.response.Future;

/**
 * Regression tests for a client that never reported a lost connection because
 * the executor thread blocked forever while enqueuing a message for a dead
 * socket. None of these tests need a running Wörterbuch server.
 */
public class ConnectionLossTest {

	private static final Duration TIMEOUT = Duration.ofSeconds(10);

	private final List<AutoCloseable> resources = new ArrayList<>();

	@After
	public void cleanUp() throws Exception {
		for (final var r : this.resources) {
			r.close();
		}
	}

	// ---- TcpClientSocket against a real local TCP server ----

	@Test
	public void tcpSocketReportsServerClosingConnectionExactlyOnce() throws Throwable {

		final var server = this.server();
		final var codes = new CopyOnWriteArrayList<Integer>();

		final var socket = this.tcpSocket(server);
		socket.open(msg -> {
		}, (code, reason, cause) -> codes.add(code), 1, TimeUnit.SECONDS);

		final var accepted = server.accept();
		accepted.close();

		this.awaitCondition(() -> !codes.isEmpty());
		Thread.sleep(200);
		Assert.assertEquals(List.of(TcpClientSocket.CODE_STREAM_CLOSED), codes);

		final var start = System.nanoTime();
		this.assertSendFails(socket);
		Assert.assertTrue("send on dead socket must fail fast",
				Duration.ofNanos(System.nanoTime() - start).toMillis() < 500);
	}

	@Test
	public void tcpSocketReportsStuckWriteAndNeverBlocksSender() throws Throwable {

		final var server = this.server();
		final var codes = new CopyOnWriteArrayList<Integer>();

		final var socket = this.tcpSocket(server);
		socket.open(msg -> {
		}, (code, reason, cause) -> codes.add(code), 500, TimeUnit.MILLISECONDS);

		// accept but never read, so the client's socket buffers fill up
		final var accepted = server.accept();
		this.resources.add(accepted);

		final var bigMessage = "x".repeat(1024 * 1024);
		final var start = System.nanoTime();
		try {
			while (true) {
				socket.sendString(bigMessage);
				Assert.assertTrue("sendString must not block forever",
						Duration.ofNanos(System.nanoTime() - start).compareTo(ConnectionLossTest.TIMEOUT) < 0);
			}
		} catch (final IOException e) {
			// expected: either the send timeout or "disconnected"
		}

		this.awaitCondition(() -> !codes.isEmpty());
		Thread.sleep(200);
		Assert.assertEquals(List.of(TcpClientSocket.CODE_WRITE_ERROR), codes);
	}

	@Test
	public void tcpSocketCloseDoesNotReportConnectionLoss() throws Throwable {

		final var server = this.server();
		final var codes = new CopyOnWriteArrayList<Integer>();

		final var socket = this.tcpSocket(server);
		socket.open(msg -> {
		}, (code, reason, cause) -> codes.add(code), 1, TimeUnit.SECONDS);
		this.resources.add(server.accept());

		socket.close();
		Thread.sleep(300);

		Assert.assertTrue(codes.isEmpty());
		this.assertSendFails(socket);
	}

	// ---- WorterbuchClientImpl with a fake socket ----

	@Test
	public void connectionLossFailsPendingRequestsAndNotifiesOnce() throws Exception {

		final var fake = new FakeSocket();
		final var callbacks = new Callbacks();
		final var client = this.client(fake, callbacks);
		client.connectionEstablished();

		final var pendingGet = client.get("some/key", String.class);
		final var pendingSet = client.set("some/key", "value");

		client.connectionLost(0, "stream closed", null);
		client.connectionLost(2, "socket read error", null);

		this.assertFailsWithConnectionError(pendingGet);
		this.assertFailsWithConnectionError(pendingSet);

		this.awaitCondition(() -> callbacks.disconnects.get() > 0);
		Thread.sleep(200);
		Assert.assertEquals(1, callbacks.disconnects.get());
		Assert.assertEquals(List.of(0), callbacks.disconnectCodes);
		Assert.assertEquals(0, callbacks.errors.get());
		Assert.assertTrue(fake.executor.awaitTermination(1, TimeUnit.SECONDS));
	}

	@Test
	public void sendFailureFailsPendingRequestsAndNotifiesOnce() throws Exception {

		final var fake = new FakeSocket();
		fake.failSends = true;
		final var callbacks = new Callbacks();
		final var client = this.client(fake, callbacks);
		client.connectionEstablished();

		final var futures = new ArrayList<Future<?>>();
		for (var i = 0; i < 20; i++) {
			futures.add(client.get("some/key", String.class));
		}

		for (final var f : futures) {
			this.assertFailsWithConnectionError(f);
		}

		this.awaitCondition(() -> callbacks.disconnects.get() > 0);
		Thread.sleep(200);
		Assert.assertEquals(1, callbacks.disconnects.get());
		Assert.assertEquals(List.of(TcpClientSocket.CODE_WRITE_ERROR), callbacks.disconnectCodes);
		Assert.assertEquals(1, callbacks.errors.get());
	}

	@Test
	public void closeFailsPendingRequestsWithConnectionErrorWithoutOnDisconnect() throws Exception {

		final var fake = new FakeSocket();
		fake.holdSends = true;
		final var callbacks = new Callbacks();
		final var client = this.client(fake, callbacks);
		client.connectionEstablished();

		final var pending = client.get("some/key", String.class);

		client.close();

		this.assertFailsWithConnectionError(pending);
		Thread.sleep(200);
		Assert.assertEquals(0, callbacks.disconnects.get());
		Assert.assertEquals(0, callbacks.errors.get());
		Assert.assertTrue(fake.executor.awaitTermination(1, TimeUnit.SECONDS));
	}

	@Test
	public void requestsAfterCloseFailImmediately() throws Exception {

		final var fake = new FakeSocket();
		final var client = this.client(fake, new Callbacks());
		client.connectionEstablished();
		client.close();

		this.assertFailsWithConnectionError(client.get("some/key", String.class));
		this.assertFailsWithConnectionError(client.set("some/key", "value"));
	}

	@Test
	public void connectionLossDuringHandshakeDoesNotNotifyOnDisconnect() throws Exception {

		final var fake = new FakeSocket();
		final var callbacks = new Callbacks();
		final var client = this.client(fake, callbacks);

		client.connectionLost(0, "stream closed", null);
		Thread.sleep(200);

		Assert.assertEquals(0, callbacks.disconnects.get());
	}

	// ---- helpers ----

	private ServerSocket server() throws IOException {
		final var server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
		this.resources.add(server);
		return server;
	}

	private TcpClientSocket tcpSocket(final ServerSocket server) throws Exception {
		final var exec = Executors.newSingleThreadExecutor();
		this.resources.add(exec::shutdownNow);
		final var socket = new TcpClientSocket(exec, new URI("tcp://127.0.0.1:" + server.getLocalPort()), e -> {
		}, 1);
		this.resources.add(socket);
		return socket;
	}

	private WorterbuchClientImpl client(final FakeSocket fake, final Callbacks callbacks) {
		final var client = new WorterbuchClientImpl(fake, fake.executor, callbacks::onDisconnect, callbacks::onError);
		this.resources.add(client);
		return client;
	}

	private void assertSendFails(final TcpClientSocket socket) throws InterruptedException {
		try {
			socket.sendString("{}");
			Assert.fail("send on closed socket should fail");
		} catch (final IOException e) {
			// expected
		}
	}

	private void assertFailsWithConnectionError(final Future<?> future) throws InterruptedException {
		try {
			future.await(ConnectionLossTest.TIMEOUT);
			Assert.fail("request should have failed");
		} catch (final ConnectionError e) {
			// expected
		} catch (final java.util.concurrent.TimeoutException e) {
			Assert.fail("request was never completed");
		}
	}

	private void awaitCondition(final java.util.function.BooleanSupplier condition) throws InterruptedException {
		final var deadline = System.nanoTime() + ConnectionLossTest.TIMEOUT.toNanos();
		while (!condition.getAsBoolean()) {
			if (System.nanoTime() > deadline) {
				Assert.fail("condition not met within " + ConnectionLossTest.TIMEOUT);
			}
			Thread.sleep(10);
		}
	}

	private static class Callbacks {
		final AtomicInteger disconnects = new AtomicInteger();
		final List<Integer> disconnectCodes = new CopyOnWriteArrayList<>();
		final AtomicInteger errors = new AtomicInteger();

		void onDisconnect(final Integer code, final String reason) {
			this.disconnects.incrementAndGet();
			this.disconnectCodes.add(code);
		}

		void onError(final WorterbuchException e) {
			this.errors.incrementAndGet();
		}
	}

	private static class FakeSocket implements ClientSocket {

		final ExecutorService executor = Executors.newSingleThreadExecutor();
		volatile boolean failSends;
		volatile boolean holdSends;

		@Override
		public void sendString(final String json) throws IOException, InterruptedException {
			if (this.failSends) {
				throw new IOException("send timeout exceeded");
			}
			if (this.holdSends) {
				Thread.sleep(100);
			}
		}

		@Override
		public void close() {
		}

		@Override
		public ExecutorService executor() {
			return this.executor;
		}
	}
}
