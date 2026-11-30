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
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousSocketChannel;
import java.nio.channels.CompletionHandler;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bbmsoft.worterbuch.client.error.ConnectionError;
import net.bbmsoft.worterbuch.client.error.UnhandledCallbackException;
import net.bbmsoft.worterbuch.client.error.WorterbuchException;

public final class TcpClientSocket implements ClientSocket {

	public static final int CODE_STREAM_CLOSED = 0;
	public static final int CODE_INTERRUPTED = 1;
	public static final int CODE_READ_ERROR = 2;
	public static final int CODE_WRITE_ERROR = 3;

	private final Logger log = LoggerFactory.getLogger(this.getClass());

	private final URI uri;
	private final AsynchronousSocketChannel socket;
	private final Consumer<WorterbuchException> onError;
	private final LinkedBlockingQueue<String> outs;
	private final AtomicBoolean disconnected;
	private final ExecutorService executor;

	private volatile ConnectionLostHandler onConnectionLost;
	private volatile Thread receiveThread;
	private volatile Thread transmitThread;

	public TcpClientSocket(final ExecutorService executor, final URI uri, final Consumer<WorterbuchException> onError,
			final int bufferSize) throws IOException {

		this.executor = executor;
		this.uri = uri;
		this.socket = AsynchronousSocketChannel.open();
		this.onError = onError;
		this.outs = new LinkedBlockingQueue<>(bufferSize);
		this.disconnected = new AtomicBoolean();

		this.socket.setOption(StandardSocketOptions.SO_KEEPALIVE, true);
		this.socket.setOption(StandardSocketOptions.TCP_NODELAY, true);

	}

	public void open(final MessageConsumer messageConsumer, final ConnectionLostHandler onConnectionLost,
			final long writeTimeout, final TimeUnit timeoutUnit) throws Throwable {

		this.onConnectionLost = onConnectionLost;

		final var error = new SynchronousQueue<Optional<Throwable>>();

		this.socket.connect(new InetSocketAddress(this.uri.getHost(), this.uri.getPort()), this.socket,
				new CompletionHandler<Void, AsynchronousSocketChannel>() {
					@Override
					public void completed(final Void result, final AsynchronousSocketChannel channel) {
						TcpClientSocket.this.receiveThread = new Thread(() -> {
							TcpClientSocket.this.receiveLoop(messageConsumer);
						}, "wortebruch-client-tcp-rx");
						TcpClientSocket.this.receiveThread.start();
						TcpClientSocket.this.transmitThread = new Thread(() -> {
							TcpClientSocket.this.transmitLoop(writeTimeout, timeoutUnit);
						}, "wortebruch-client-tcp-tx");
						TcpClientSocket.this.transmitThread.start();

						try {
							error.offer(Optional.empty(), Config.CONNECT_TIMEOUT, TimeUnit.SECONDS);
						} catch (final InterruptedException e) {
							Thread.currentThread().interrupt();
						}
					}

					@Override
					public void failed(final Throwable exc, final AsynchronousSocketChannel channel) {
						try {
							error.offer(Optional.of(exc), Config.CONNECT_TIMEOUT, TimeUnit.SECONDS);
						} catch (final InterruptedException e) {
							Thread.currentThread().interrupt();
						}
					}
				});

		Optional<Throwable> res = null;
		try {
			res = error.poll(Config.CONNECT_TIMEOUT, TimeUnit.SECONDS);
		} catch (final InterruptedException e) {
			Thread.currentThread().interrupt();
		}

		if (res == null) {
			throw new TimeoutException("connection attempt timed out");
		}

		if (res.isPresent()) {
			throw res.get();
		}
	}

	/**
	 * Enqueues a message for transmission. Never blocks longer than
	 * {@link Config#SEND_TIMEOUT} seconds.
	 *
	 * @throws IOException if the socket is already disconnected or the message
	 *                     could not be enqueued within the send timeout
	 */
	@Override
	public void sendString(final String json) throws IOException, InterruptedException {
		if (this.disconnected.get()) {
			throw new IOException("disconnected");
		}

		if (!this.outs.offer(json, Config.SEND_TIMEOUT, TimeUnit.SECONDS)) {
			throw new IOException("send timeout exceeded");
		}
	}

	/**
	 * Closes the socket without notifying the {@link ConnectionLostHandler}.
	 */
	@Override
	public void close() {
		this.disconnected.set(true);
		this.shutdown();
	}

	@Override
	public ExecutorService executor() {
		return this.executor;
	}

	/**
	 * Tears down the connection and notifies the {@link ConnectionLostHandler}
	 * exactly once, unless the socket has already been closed/disconnected.
	 */
	private void connectionLost(final int code, final String reason, final WorterbuchException cause) {

		if (this.disconnected.getAndSet(true)) {
			return;
		}

		this.log.debug("TCP connection lost: {}", reason);

		this.shutdown();

		final var handler = this.onConnectionLost;
		if (handler != null) {
			handler.connectionLost(code, reason, cause);
		}
	}

	private void shutdown() {
		final var self = Thread.currentThread();

		final var rx = this.receiveThread;
		if ((rx != null) && (rx != self)) {
			rx.interrupt();
		}
		final var tx = this.transmitThread;
		if ((tx != null) && (tx != self)) {
			tx.interrupt();
		}

		try {
			this.socket.close();
		} catch (final IOException e) {
			this.log.debug("Error closing socket: {}", e.getMessage());
		}
	}

	private void receiveLoop(final MessageConsumer messageConsumer) {

		final var buf = ByteBuffer.allocate(1024);
		var sb = new StringBuilder();

		while (!this.disconnected.get()) {

			buf.clear();

			final int read;
			try {
				read = this.socket.read(buf).get();
			} catch (final InterruptedException e) {
				this.connectionLost(TcpClientSocket.CODE_INTERRUPTED, "thread interrupted", null);
				break;
			} catch (final ExecutionException e) {
				this.connectionLost(TcpClientSocket.CODE_READ_ERROR, "socket read error",
						new ConnectionError("error reading from socket", e.getCause()));
				break;
			}

			if (read == -1) {
				this.connectionLost(TcpClientSocket.CODE_STREAM_CLOSED, "stream closed", null);
				break;
			}

			var str = new String(buf.array(), 0, read, StandardCharsets.UTF_8);

			while (!str.isEmpty()) {
				final var lineBreak = str.indexOf('\n');
				if (lineBreak == -1) {
					sb.append(str);
					break;
				} else {
					sb.append(str.substring(0, lineBreak));
					final var line = sb.toString();
					sb = new StringBuilder();
					if (!line.isBlank()) {
						try {
							messageConsumer.accept(line);
						} catch (final UnhandledCallbackException e) {
							final var onError = this.onError;
							ExecUtil.tryExecute(this.executor, () -> onError.accept(e));
						}
					}
					str = str.substring(lineBreak + 1);
				}
			}
		}

		this.log.debug("TCP socket receiver loop closed.");
	}

	private void transmitLoop(final long timeout, final TimeUnit timeoutUnit) {

		while (!this.disconnected.get()) {

			final String json;
			try {
				json = this.outs.take();
			} catch (final InterruptedException e) {
				this.connectionLost(TcpClientSocket.CODE_INTERRUPTED, "thread interrupted", null);
				break;
			}

			final var buf = ByteBuffer.wrap((json + "\n").getBytes(StandardCharsets.UTF_8));

			try {
				while (buf.hasRemaining()) {
					this.socket.write(buf).get(timeout, timeoutUnit);
				}
			} catch (final InterruptedException e) {
				this.connectionLost(TcpClientSocket.CODE_INTERRUPTED, "thread interrupted", null);
				break;
			} catch (final ExecutionException e) {
				this.connectionLost(TcpClientSocket.CODE_WRITE_ERROR, "socket write error",
						new ConnectionError("error writing to socket", e.getCause()));
				break;
			} catch (final TimeoutException e) {
				this.connectionLost(TcpClientSocket.CODE_WRITE_ERROR, "socket write error",
						new ConnectionError("error writing to socket", e));
				break;
			}
		}

		this.log.debug("TCP socket transmitter loop closed.");
	}
}
