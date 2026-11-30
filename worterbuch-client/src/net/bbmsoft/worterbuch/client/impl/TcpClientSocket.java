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
import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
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

	/** Size of a single socket read. */
	static final int READ_BUFFER_SIZE = 64 * 1024;

	private final Logger log = LoggerFactory.getLogger(this.getClass());

	private final URI uri;
	private final AsynchronousSocketChannel socket;
	private final Consumer<WorterbuchException> onError;
	private final LinkedBlockingQueue<String> outs;
	private final AtomicBoolean disconnected;
	private final ExecutorService executor;
	private final LinkedBlockingQueue<Object> received;
	private final AtomicLong queuedBytes;
	private final long receiveBufferLimit;

	private volatile ConnectionLostHandler onConnectionLost;
	private volatile Thread receiveThread;
	private volatile Thread processThread;
	private volatile Thread transmitThread;

	public TcpClientSocket(final ExecutorService executor, final URI uri, final Consumer<WorterbuchException> onError,
			final int bufferSize) throws IOException {
		this(executor, uri, onError, bufferSize, Config.RECEIVE_BUFFER_LIMIT_MB * 1024L * 1024L);
	}

	/**
	 * @param receiveBufferLimit maximum number of bytes of received but not yet
	 *                           processed messages before the connection is
	 *                           dropped; {@code <= 0} means unlimited
	 */
	TcpClientSocket(final ExecutorService executor, final URI uri, final Consumer<WorterbuchException> onError,
			final int bufferSize, final long receiveBufferLimit) throws IOException {

		this.executor = executor;
		this.uri = uri;
		this.socket = AsynchronousSocketChannel.open();
		this.onError = onError;
		this.outs = new LinkedBlockingQueue<>(bufferSize);
		this.disconnected = new AtomicBoolean();
		this.received = new LinkedBlockingQueue<>();
		this.queuedBytes = new AtomicLong();
		this.receiveBufferLimit = receiveBufferLimit;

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
						TcpClientSocket.this.processThread = new Thread(() -> {
							TcpClientSocket.this.processLoop(messageConsumer);
						}, "wortebruch-client-tcp-proc");
						TcpClientSocket.this.processThread.start();
						TcpClientSocket.this.receiveThread = new Thread(() -> {
							TcpClientSocket.this.receiveLoop();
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
		final var proc = this.processThread;
		if ((proc != null) && (proc != self)) {
			proc.interrupt();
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

	/**
	 * Reads from the socket as fast as the network delivers and never runs user
	 * code: complete lines are handed to {@link #processLoop(MessageConsumer)} via
	 * {@link #received}. This keeps the TCP receive window open while a large
	 * message (e.g. the initial pState of a big subscription) is being parsed, so
	 * the server never sees a zero window that would make its kernel abort the
	 * connection after TCP_USER_TIMEOUT.
	 * <p>
	 * Lines are split on raw bytes ('\n' never occurs inside a multi-byte UTF-8
	 * sequence) and decoded as a whole, so characters spanning two reads are not
	 * corrupted.
	 */
	private void receiveLoop() {

		final var buf = ByteBuffer.allocate(TcpClientSocket.READ_BUFFER_SIZE);
		var line = new LineBuffer();

		while (!this.disconnected.get()) {

			buf.clear();

			final int read;
			try {
				read = this.socket.read(buf).get();
			} catch (final InterruptedException e) {
				this.connectionLost(TcpClientSocket.CODE_INTERRUPTED, "thread interrupted", null);
				break;
			} catch (final ExecutionException e) {
				// dispatch everything received so far before reporting the loss
				this.received.add(new End(TcpClientSocket.CODE_READ_ERROR, "socket read error",
						new ConnectionError("error reading from socket", e.getCause())));
				break;
			}

			if (read == -1) {
				this.received.add(new End(TcpClientSocket.CODE_STREAM_CLOSED, "stream closed", null));
				break;
			}

			final var bytes = buf.array();
			var from = 0;
			for (var i = 0; i < read; i++) {
				if (bytes[i] == '\n') {
					line.append(bytes, from, i - from);
					from = i + 1;
					if (!this.enqueue(line)) {
						this.log.debug("TCP socket receiver loop closed.");
						return;
					}
					line = new LineBuffer();
				}
			}
			line.append(bytes, from, read - from);
		}

		this.log.debug("TCP socket receiver loop closed.");
	}

	/**
	 * Hands a complete line to the processing thread. Never blocks: blocking here
	 * would stop reading and bring back the zero-window problem. Instead, if the
	 * processing thread falls behind by more than {@link #receiveBufferLimit}
	 * bytes, the connection is dropped deliberately (and reported like any other
	 * read error) rather than letting the heap grow without bound. A line is always
	 * accepted when nothing else is pending, so a single message larger than the
	 * limit can still be received.
	 *
	 * @return {@code false} if the connection was dropped
	 */
	private boolean enqueue(final LineBuffer line) {
		final long size = line.capacity();
		final var pending = this.queuedBytes.addAndGet(size);
		if ((this.receiveBufferLimit > 0) && (pending > this.receiveBufferLimit) && (pending != size)) {
			this.queuedBytes.addAndGet(-size);
			this.log.error(
					"Incoming messages are not processed fast enough ({} bytes pending, limit {}), dropping connection.",
					pending, this.receiveBufferLimit);
			this.connectionLost(TcpClientSocket.CODE_READ_ERROR, "receive buffer overflow",
					new ConnectionError("receive buffer overflow: " + pending + " bytes pending", null));
			return false;
		}
		this.received.add(line);
		return true;
	}

	/**
	 * Decodes and dispatches the received lines one by one, in the order they were
	 * received, on a single thread per connection. A connection loss detected by
	 * the receiver is reported only after all lines received before it have been
	 * dispatched, as with the former single-threaded receiver.
	 */
	private void processLoop(final MessageConsumer messageConsumer) {

		while (!this.disconnected.get()) {

			final Object item;
			try {
				item = this.received.take();
			} catch (final InterruptedException e) {
				this.connectionLost(TcpClientSocket.CODE_INTERRUPTED, "thread interrupted", null);
				break;
			}

			if (item instanceof End) {
				final var end = (End) item;
				this.connectionLost(end.code, end.reason, end.cause);
				break;
			}

			final var lineBuffer = (LineBuffer) item;
			this.queuedBytes.addAndGet(-lineBuffer.capacity());

			if (this.disconnected.get()) {
				break;
			}

			final var line = lineBuffer.decode();
			if (!line.isBlank()) {
				try {
					messageConsumer.accept(line);
				} catch (final UnhandledCallbackException e) {
					final var onError = this.onError;
					ExecUtil.tryExecute(this.executor, () -> onError.accept(e));
				}
			}
		}

		this.received.clear();
		this.log.debug("TCP socket processing loop closed.");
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

	/** Marks the end of the received stream and carries the reason. */
	private static final class End {
		final int code;
		final String reason;
		final WorterbuchException cause;

		End(final int code, final String reason, final WorterbuchException cause) {
			this.code = code;
			this.reason = reason;
			this.cause = cause;
		}
	}

	/** Growable buffer holding the raw UTF-8 bytes of one line. */
	private static final class LineBuffer {

		private byte[] bytes = new byte[256];
		private int length;

		void append(final byte[] src, final int offset, final int len) {
			if (len <= 0) {
				return;
			}
			final var required = this.length + len;
			if (required > this.bytes.length) {
				this.bytes = Arrays.copyOf(this.bytes, Math.max(required, this.bytes.length * 2));
			}
			System.arraycopy(src, offset, this.bytes, this.length, len);
			this.length = required;
		}

		int capacity() {
			return this.bytes.length;
		}

		String decode() {
			return new String(this.bytes, 0, this.length, StandardCharsets.UTF_8);
		}
	}
}
