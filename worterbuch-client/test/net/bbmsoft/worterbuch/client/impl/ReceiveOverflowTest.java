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
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.After;
import org.junit.Assert;
import org.junit.Test;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import net.bbmsoft.worterbuch.client.error.ConnectionError;
import net.bbmsoft.worterbuch.client.error.WorterbuchException;

/**
 * If the consumer falls behind by more than the receive buffer limit, the
 * connection is dropped (reported once as a read error) instead of blocking the
 * reader or growing the heap without bound. A single line larger than the limit
 * is still accepted.
 */
public class ReceiveOverflowTest {

	private static final Duration TIMEOUT = Duration.ofSeconds(20);
	private static final long LIMIT = 4L * 1024 * 1024;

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

	@Test
	public void singleLineLargerThanLimitIsAccepted() throws Throwable {

		final var server = this.server();
		final var received = new CopyOnWriteArrayList<Integer>();
		final var codes = new CopyOnWriteArrayList<Integer>();

		final var socket = this.tcpSocket(server);
		socket.open(msg -> received.add(msg.length()), (code, reason, cause) -> codes.add(code), 1, TimeUnit.SECONDS);

		final var accepted = server.accept();
		this.resources.add(accepted);
		final var out = accepted.getOutputStream();
		ReceivePathTest.writeLine(out, 3 * ReceiveOverflowTest.LIMIT, new AtomicLong());
		out.flush();

		this.awaitCondition(() -> received.size() == 1);
		Assert.assertEquals(List.of((int) (3 * ReceiveOverflowTest.LIMIT)), received);
		Assert.assertTrue(codes.isEmpty());
	}

	@Test
	@SuppressFBWarnings
	public void slowConsumerBeyondLimitDropsConnectionOnce() throws Throwable {

		final var server = this.server();
		final var codes = new CopyOnWriteArrayList<Integer>();
		final var causes = new CopyOnWriteArrayList<WorterbuchException>();
		final var release = new CountDownLatch(1);

		final var socket = this.tcpSocket(server);
		socket.open(msg -> {
			try {
				release.await(ReceiveOverflowTest.TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
			} catch (final InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}, (code, reason, cause) -> {
			codes.add(code);
			causes.add(cause);
		}, 1, TimeUnit.SECONDS);

		final var accepted = server.accept();
		this.resources.add(accepted);

		final var writer = new Thread(() -> {
			try {
				final var out = accepted.getOutputStream();
				for (var i = 0; i < 64; i++) {
					ReceivePathTest.writeLine(out, 256 * 1024, new AtomicLong());
				}
				out.flush();
			} catch (final IOException e) {
				// expected once the client drops the connection
			}
		});
		writer.setDaemon(true);
		writer.start();

		this.awaitCondition(() -> !codes.isEmpty());
		release.countDown();
		Thread.sleep(300);
		Assert.assertEquals(List.of(TcpClientSocket.CODE_READ_ERROR), codes);
		Assert.assertTrue(causes.get(0) instanceof ConnectionError);
	}

	private ServerSocket server() throws IOException {
		final var server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
		this.resources.add(server);
		return server;
	}

	private TcpClientSocket tcpSocket(final ServerSocket server) throws Exception {
		final var exec = Executors.newSingleThreadExecutor();
		this.resources.add(exec::shutdownNow);
		final var socket = new TcpClientSocket(exec, new URI("tcp://127.0.0.1:" + server.getLocalPort()), e -> {
		}, 1, ReceiveOverflowTest.LIMIT);
		this.resources.add(socket);
		return socket;
	}

	private void awaitCondition(final java.util.function.BooleanSupplier condition) throws InterruptedException {
		final var deadline = System.nanoTime() + ReceiveOverflowTest.TIMEOUT.toNanos();
		while (!condition.getAsBoolean()) {
			if (System.nanoTime() > deadline) {
				Assert.fail("condition not met within " + ReceiveOverflowTest.TIMEOUT);
			}
			Thread.sleep(10);
		}
	}
}
