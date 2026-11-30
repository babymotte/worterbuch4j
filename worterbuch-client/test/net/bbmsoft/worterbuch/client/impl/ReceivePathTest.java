/*
 *  Worterbuch Java client library
 *
 *  Copyright (C) 2024 Michael Bachmann
 *
 *  This program is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU Affero General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  This program is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU Affero General Public License for more details.
 *
 *  You should have received a copy of the GNU Affero General Public License
 *  along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package net.bbmsoft.worterbuch.client.impl;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.After;
import org.junit.Assert;
import org.junit.Test;

import net.bbmsoft.worterbuch.client.api.TypedPStateEvent;

/**
 * Tests for the TCP receive path: the socket must keep reading while a large
 * message is being processed (otherwise the TCP receive window drops to zero and
 * the server aborts the connection after its TCP_USER_TIMEOUT), multi-byte UTF-8
 * characters must survive read-buffer boundaries, and message order as well as
 * the disconnect semantics must stay unchanged. None of these tests need a
 * running Wörterbuch server.
 */
public class ReceivePathTest {

	private static final Duration TIMEOUT = Duration.ofSeconds(20);

	/** Size of the synthetic large line, override with -Dwb.test.bigLineMb=100 */
	private static final int BIG_LINE_MB = Integer.getInteger("wb.test.bigLineMb", 64);

	/** Size of the synthetic pState, override with -Dwb.test.pStateMb=50 */
	private static final int PSTATE_MB = Integer.getInteger("wb.test.pStateMb", 24);

	private final List<AutoCloseable> resources = new ArrayList<>();

	@After
	public void cleanUp() throws Exception {
		for (final var r : this.resources) {
			try {
				r.close();
			} catch (final Exception e) {
				// ignore
			}
		}
	}

	/**
	 * While the consumer is busy with the first (huge) message, the socket must
	 * keep draining the connection so the server can finish writing.
	 */
	@Test
	public void socketKeepsReadingWhileConsumerIsBusy() throws Throwable {

		final var server = this.server();
		final var received = new CopyOnWriteArrayList<Integer>();
		final var release = new CountDownLatch(1);

		final var socket = this.tcpSocket(server);
		socket.open(msg -> {
			received.add(msg.length());
			if (received.size() == 1) {
				// simulate a long-running parse/dispatch of the first message
				try {
					release.await(ReceivePathTest.TIMEOUT.toMillis() * 2, TimeUnit.MILLISECONDS);
				} catch (final InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}
		}, (code, reason, cause) -> {
		}, 1, TimeUnit.SECONDS);

		final var accepted = server.accept();
		this.resources.add(accepted);

		final long bigLen = ReceivePathTest.BIG_LINE_MB * 1024L * 1024L;
		final var written = new AtomicLong();
		final var writeDone = new CountDownLatch(1);
		final var writeError = new AtomicReference<Throwable>();

		final var writer = new Thread(() -> {
			try {
				final var out = accepted.getOutputStream();
				out.write("small-1\n".getBytes(StandardCharsets.US_ASCII));
				ReceivePathTest.writeLine(out, bigLen, written);
				out.write("small-2\n".getBytes(StandardCharsets.US_ASCII));
				out.flush();
				writeDone.countDown();
			} catch (final Throwable th) {
				writeError.set(th);
			}
		}, "test-server-writer");
		writer.setDaemon(true);

		final var start = System.nanoTime();
		writer.start();
		final var finished = writeDone.await(ReceivePathTest.TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
		final var elapsedMs = Duration.ofNanos(System.nanoTime() - start).toMillis();

		System.out.printf(
				"[ReceivePathTest] consumer blocked on message 1; server wrote %d of %d bytes (%.1f MB) in %d ms, finished=%s%n",
				written.get(), bigLen, written.get() / 1024.0 / 1024.0, elapsedMs, finished);

		Assert.assertNull(writeError.get());
		Assert.assertTrue("server write stalled at " + written.get() + " of " + bigLen
				+ " bytes while the consumer was busy (TCP zero window)", finished);

		release.countDown();
		this.awaitCondition(() -> received.size() == 3);
		Assert.assertEquals(List.of(7, (int) bigLen, 7), received);
	}

	/**
	 * Multi-byte UTF-8 characters (2, 3 and 4 bytes) at every possible offset
	 * relative to the read-buffer size must be decoded correctly.
	 */
	@Test
	public void multiByteUtf8SurvivesReadBufferBoundaries() throws Throwable {

		final var server = this.server();
		final var received = new CopyOnWriteArrayList<String>();

		final var socket = this.tcpSocket(server);
		socket.open(received::add, (code, reason, cause) -> {
		}, 1, TimeUnit.SECONDS);

		final var accepted = server.accept();
		this.resources.add(accepted);

		final var expected = new ArrayList<String>();
		// shift the multi-byte characters across buffer boundaries (1 KiB old, 64
		// KiB new) by prefixing a varying number of ASCII bytes
		for (var shift = 0; shift < 8; shift++) {
			final var sb = new StringBuilder("{\"label\":\"");
			sb.append("x".repeat(shift));
			while (sb.length() < 200_000) {
				sb.append("Größe Ä ö ü ß € ✓ 😀 ");
			}
			sb.append("\"}");
			expected.add(sb.toString());
		}

		final var out = accepted.getOutputStream();
		for (final var line : expected) {
			out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
		}
		out.flush();

		this.awaitCondition(() -> received.size() == expected.size());
		var corrupted = 0;
		for (var i = 0; i < expected.size(); i++) {
			if (!expected.get(i).equals(received.get(i))) {
				corrupted++;
			}
		}
		System.out.printf("[ReceivePathTest] UTF-8: %d of %d lines corrupted%n", corrupted, expected.size());
		Assert.assertEquals("lines with corrupted multi-byte characters", 0, corrupted);
	}

	/**
	 * Messages received before the server closes the connection are delivered in
	 * order and before the connection loss is reported, exactly once.
	 */
	@Test
	public void messagesBeforeEofAreDeliveredInOrderBeforeConnectionLoss() throws Throwable {

		final var server = this.server();
		final var events = new CopyOnWriteArrayList<String>();

		final var socket = this.tcpSocket(server);
		socket.open(msg -> {
			if (msg.endsWith("0")) {
				// a slow consumer every now and then
				try {
					Thread.sleep(2);
				} catch (final InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}
			events.add(msg);
		}, (code, reason, cause) -> events.add("lost:" + code), 1, TimeUnit.SECONDS);

		final var accepted = server.accept();
		final var out = accepted.getOutputStream();
		final var expected = new ArrayList<String>();
		final var sb = new StringBuilder();
		for (var i = 0; i < 2_000; i++) {
			final var msg = "{\"n\":" + i + "}";
			expected.add(msg);
			sb.append(msg).append('\n');
			if (i % 100 == 0) {
				// blank lines are skipped
				sb.append("\n \n");
			}
		}
		out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
		out.flush();
		accepted.close();

		expected.add("lost:" + TcpClientSocket.CODE_STREAM_CLOSED);
		this.awaitCondition(() -> events.size() >= expected.size());
		Thread.sleep(200);
		Assert.assertEquals(expected, events);
	}

	/**
	 * Measures the time the parse of a large pState takes in
	 * {@link WorterbuchClientImpl#messageReceived(String)} and checks the result.
	 */
	@Test
	public void largePStateIsParsedCorrectly() throws Throwable {

		final var fake = new FakeSocket();
		final var client = new WorterbuchClientImpl(fake, fake.executor, (c, r) -> {
		}, e -> {
		});
		this.resources.add(client);

		final var events = new CopyOnWriteArrayList<TypedPStateEvent<Item>>();
		final var tid = client.pSubscribe("stagenet/#", false, false, Optional.empty(), Item.class, events::add)
				.transactionId();

		final var sb = new StringBuilder(ReceivePathTest.PSTATE_MB * 1024 * 1024 + 1024);
		sb.append("{\"pState\":{\"transactionId\":").append(tid)
				.append(",\"requestPattern\":\"stagenet/#\",\"keyValuePairs\":[");
		var count = 0;
		while (sb.length() < ReceivePathTest.PSTATE_MB * 1024 * 1024) {
			if (count > 0) {
				sb.append(',');
			}
			sb.append("{\"key\":\"stagenet/properties/device-").append(count)
					.append("/state\",\"value\":{\"id\":").append(count).append(",\"label\":\"Gerät ").append(count)
					.append(" Größe ✓\",\"level\":").append(count * 0.25)
					.append(",\"online\":true,\"tags\":[\"a\",\"b\",\"c\"],\"attrs\":{\"x\":1,\"y\":\"z\"}}}");
			count++;
		}
		sb.append("]}}");
		final var message = sb.toString();

		// warm up once, then measure
		final var times = new ArrayList<Long>();
		for (var i = 0; i < 4; i++) {
			events.clear();
			final var start = System.nanoTime();
			client.messageReceived(message);
			final var ms = Duration.ofNanos(System.nanoTime() - start).toMillis();
			if (i > 0) {
				times.add(ms);
			}
			Assert.assertEquals(1, events.size());
		}
		times.sort(Long::compare);
		System.out.printf("[ReceivePathTest] pState %.1f MB, %d kvps: messageReceived took %s ms (median %d ms)%n",
				message.length() / 1024.0 / 1024.0, count, times, times.get(times.size() / 2));

		final var kvps = events.get(0).keyValuePairs;
		Assert.assertEquals(count, kvps.size());
		final var last = kvps.get(count - 1);
		Assert.assertEquals("stagenet/properties/device-" + (count - 1) + "/state", last.getKey());
		Assert.assertEquals(count - 1, last.getValue().id);
		Assert.assertEquals("Gerät " + (count - 1) + " Größe ✓", last.getValue().label);
		Assert.assertEquals((count - 1) * 0.25, last.getValue().level, 0.0);
		Assert.assertEquals(List.of("a", "b", "c"), last.getValue().tags);
	}

	// ---- helpers ----

	public static class Item {
		public long id;
		public String label;
		public double level;
		public boolean online;
		public List<String> tags;
		public java.util.Map<String, Object> attrs;
	}

	static void writeLine(final OutputStream out, final long len, final AtomicLong written) throws IOException {
		final var chunk = new byte[64 * 1024];
		java.util.Arrays.fill(chunk, (byte) 'x');
		var remaining = len;
		while (remaining > 0) {
			final var n = (int) Math.min(chunk.length, remaining);
			out.write(chunk, 0, n);
			remaining -= n;
			written.addAndGet(n);
		}
		out.write('\n');
	}

	ServerSocket server() throws IOException {
		final var server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
		this.resources.add(server);
		return server;
	}

	TcpClientSocket tcpSocket(final ServerSocket server) throws Exception {
		final var exec = Executors.newSingleThreadExecutor();
		this.resources.add(exec::shutdownNow);
		final var socket = new TcpClientSocket(exec, new URI("tcp://127.0.0.1:" + server.getLocalPort()), e -> {
		}, 1);
		this.resources.add(socket);
		return socket;
	}

	void awaitCondition(final java.util.function.BooleanSupplier condition) throws InterruptedException {
		final var deadline = System.nanoTime() + ReceivePathTest.TIMEOUT.toNanos();
		while (!condition.getAsBoolean()) {
			if (System.nanoTime() > deadline) {
				Assert.fail("condition not met within " + ReceivePathTest.TIMEOUT);
			}
			Thread.sleep(10);
		}
	}

	static class FakeSocket implements ClientSocket {

		final ExecutorService executor = Executors.newSingleThreadExecutor();

		@Override
		public void sendString(final String json) {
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
