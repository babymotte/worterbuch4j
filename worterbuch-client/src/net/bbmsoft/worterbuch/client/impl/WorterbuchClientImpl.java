package net.bbmsoft.worterbuch.client.impl;

import java.lang.reflect.Type;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.type.TypeFactory;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import net.bbmsoft.worterbuch.client.api.ErrorCode;
import net.bbmsoft.worterbuch.client.api.TypedKeyValuePair;
import net.bbmsoft.worterbuch.client.api.TypedPStateEvent;
import net.bbmsoft.worterbuch.client.api.WorterbuchClient;
import net.bbmsoft.worterbuch.client.api.util.Tuple;
import net.bbmsoft.worterbuch.client.error.ConnectionError;
import net.bbmsoft.worterbuch.client.error.InvalidServerResponse;
import net.bbmsoft.worterbuch.client.error.UnhandledCallbackException;
import net.bbmsoft.worterbuch.client.error.WorterbuchError;
import net.bbmsoft.worterbuch.client.error.WorterbuchException;
import net.bbmsoft.worterbuch.client.impl.util.type.TypeUtil;
import net.bbmsoft.worterbuch.client.model.Err;
import net.bbmsoft.worterbuch.client.model.KeyValuePair;
import net.bbmsoft.worterbuch.client.model.Welcome;
import net.bbmsoft.worterbuch.client.pending.LsSubscription;
import net.bbmsoft.worterbuch.client.pending.PSubscription;
import net.bbmsoft.worterbuch.client.pending.PendingAck;
import net.bbmsoft.worterbuch.client.pending.PendingAuth;
import net.bbmsoft.worterbuch.client.pending.PendingCGet;
import net.bbmsoft.worterbuch.client.pending.PendingDelete;
import net.bbmsoft.worterbuch.client.pending.PendingGet;
import net.bbmsoft.worterbuch.client.pending.PendingLock;
import net.bbmsoft.worterbuch.client.pending.PendingLs;
import net.bbmsoft.worterbuch.client.pending.PendingPDelete;
import net.bbmsoft.worterbuch.client.pending.PendingPGet;
import net.bbmsoft.worterbuch.client.pending.Subscription;
import net.bbmsoft.worterbuch.client.response.Error;
import net.bbmsoft.worterbuch.client.response.Future;
import net.bbmsoft.worterbuch.client.response.Ok;
import net.bbmsoft.worterbuch.client.response.Response;

public class WorterbuchClientImpl implements WorterbuchClient {

	private static class PendingLostLocks {

		private final Map<Long, Runnable> callbacks = new TreeMap<>();
		private final Map<Long, String> keys = new TreeMap<>();
		private final Map<String, Set<Long>> tids = new TreeMap<>();

		public synchronized void register(final long transactionId, final String key, final Runnable onLockLost) {
			this.callbacks.put(transactionId, onLockLost);
			this.keys.put(transactionId, key);
			var tids = this.tids.get(key);
			if (tids == null) {
				this.tids.put(key, tids = new TreeSet<>());
			}
			tids.add(transactionId);
		}

		public synchronized Runnable lost(final long transactionId) {
			final var key = this.keys.remove(transactionId);
			final var callback = this.callbacks.remove(transactionId);
			if (key != null) {
				final var tids = this.tids.get(key);
				tids.remove(transactionId);
				if (tids.isEmpty()) {
					this.tids.remove(key);
				}
			}
			return callback;
		}

		public synchronized void released(final String key) {
			final var tids = this.tids.remove(key);
			if (tids != null) {
				for (final Long transactionId : tids) {
					this.keys.remove(transactionId);
					this.callbacks.remove(transactionId);
				}
			}
		}

		public synchronized void clear() {
			this.callbacks.clear();
			this.keys.clear();
			this.tids.clear();
		}
	}

	private static final Logger log = LoggerFactory.getLogger(WorterbuchClientImpl.class);

	private final ClientSocket client;
	private final BiConsumer<Integer, String> onDisconnect;
	private final Consumer<WorterbuchException> onError;
	/**
	 * {@code null} while the client is open, the error all pending and future
	 * requests are failed with once it is closed.
	 */
	private final AtomicReference<Throwable> closeError;
	private volatile boolean connectionEstablished;
	private final AtomicLong transactionId;
	private final ObjectMapper objectMapper;
	private final MessageSerDe messageSerde;
	private final MessageSender messageSender;

	private final AtomicReference<Consumer<Welcome>> onWelcome;

	private final AtomicReference<PendingAuth> pendingAuth;

	private final Map<Long, PendingAck> pendingAcks;
	private final Map<Long, PendingLock> pendingLocks;
	private final PendingLostLocks pendingLostLocks;

	private final Map<Long, PendingLs> pendingLss;
	private final Map<Long, PendingGet<?>> pendingGets;
	private final Map<Long, PendingPGet<?>> pendingPGets;
	private final Map<Long, PendingDelete<?>> pendingDeletes;
	private final Map<Long, PendingPDelete<?>> pendingPDeletes;
	private final Map<Long, PendingCGet<?>> pendingCGets;

	private final Map<Long, Subscription<?>> subscriptions;
	private final Map<Long, PSubscription<?>> pSubscriptions;
	private final Map<Long, LsSubscription> lsSubscriptions;

	private final Map<String, Tuple<?, Long>> casCache;

	public volatile String clientId;

	WorterbuchClientImpl(final ClientSocket client, final Executor exec, final BiConsumer<Integer, String> onDisconnect,
			final Consumer<WorterbuchException> onError) {

		this.client = Objects.requireNonNull(client);
		this.onDisconnect = Objects.requireNonNull(onDisconnect);
		this.onError = Objects.requireNonNull(onError);
		this.closeError = new AtomicReference<>();
		this.transactionId = new AtomicLong();
		this.objectMapper = new ObjectMapper();
		this.messageSerde = new MessageSerDe(this.objectMapper);
		this.messageSender = new MessageSender(this.client, Objects.requireNonNull(exec),
				e -> this.connectionLost(TcpClientSocket.CODE_WRITE_ERROR, "socket write error", e));

		this.onWelcome = new AtomicReference<>();

		this.pendingAuth = new AtomicReference<>();

		this.pendingAcks = new ConcurrentHashMap<>();
		this.pendingLocks = new ConcurrentHashMap<>();
		this.pendingLostLocks = new PendingLostLocks();

		this.pendingGets = new ConcurrentHashMap<>();
		this.pendingPGets = new ConcurrentHashMap<>();
		this.pendingDeletes = new ConcurrentHashMap<>();
		this.pendingPDeletes = new ConcurrentHashMap<>();
		this.pendingLss = new ConcurrentHashMap<>();
		this.pendingCGets = new ConcurrentHashMap<>();

		this.subscriptions = new ConcurrentHashMap<>();
		this.pSubscriptions = new ConcurrentHashMap<>();
		this.lsSubscriptions = new ConcurrentHashMap<>();

		this.casCache = new ConcurrentHashMap<>();
	}

	/**
	 * Closes the client. All pending requests are failed with a
	 * {@link ConnectionError}. The onDisconnect callback is <em>not</em> invoked,
	 * since the disconnect was requested by the user.
	 */
	@Override
	public void close() {
		this.shutdown(new ConnectionError("client closed", null));
	}

	/**
	 * Marks the connection as fully established (i.e. the handshake completed).
	 * Connection losses before that point are reported to the connector as a failed
	 * connection attempt rather than to the user's onDisconnect callback.
	 */
	void connectionEstablished() {
		this.connectionEstablished = true;
	}

	/**
	 * Called by the underlying socket (or the message sender) when the connection
	 * is lost. Closes the client, fails all pending requests and notifies the
	 * user's onError (if there is a cause) and onDisconnect callbacks exactly once.
	 * The callbacks are invoked on a dedicated thread so they cannot be blocked by
	 * the client's (possibly busy or already shut down) executor.
	 */
	void connectionLost(final int code, final String reason, final WorterbuchException cause) {

		final var error = cause != null ? cause : new ConnectionError("connection lost: " + reason, null);

		if (!this.shutdown(error) || !this.connectionEstablished) {
			return;
		}

		final var onError = this.onError;
		final var onDisconnect = this.onDisconnect;

		new Thread(() -> {
			if (cause != null) {
				try {
					onError.accept(cause);
				} catch (final Throwable th) {
					WorterbuchClientImpl.log.error("Error in onError callback", th);
				}
			}
			onDisconnect.accept(code, reason);
		}, "worterbuch-client-disconnect").start();
	}

	/**
	 * @return {@code true} if this call closed the client, {@code false} if it was
	 *         already closed
	 */
	private boolean shutdown(final Throwable error) {

		if (!this.closeError.compareAndSet(null, error)) {
			return false;
		}

		WorterbuchClientImpl.log.info("Closing worterbuch client.");
		this.client.close();
		this.failPendingRequests(error);
		this.client.executor().shutdown();
		return true;
	}

	/**
	 * Sends a message. Must be called <em>after</em> the corresponding pending
	 * request has been registered so that requests issued concurrently with or
	 * after closing the client are failed instead of hanging forever.
	 */
	private void sendMessage(final String json) {
		if (this.closeError.get() == null) {
			try {
				this.messageSender.sendMessage(json);
			} catch (final RejectedExecutionException e) {
				// executor already shut down, client is closing
			}
		}

		final var error = this.closeError.get();
		if (error != null) {
			this.failPendingRequests(error);
		}
	}

	private void failPendingRequests(final Throwable error) {

		final var pendingAuth = this.pendingAuth.getAndSet(null);
		if (pendingAuth != null) {
			pendingAuth.callback().completeExceptionally(error);
		}

		WorterbuchClientImpl.failAll(this.pendingAcks, PendingAck::callback, error);
		WorterbuchClientImpl.failAll(this.pendingCGets, PendingCGet::callback, error);
		WorterbuchClientImpl.failAll(this.pendingDeletes, PendingDelete::callback, error);
		WorterbuchClientImpl.failAll(this.pendingGets, PendingGet::callback, error);
		WorterbuchClientImpl.failAll(this.pendingLocks, PendingLock::callback, error);
		WorterbuchClientImpl.failAll(this.pendingLss, PendingLs::callback, error);
		WorterbuchClientImpl.failAll(this.pendingPDeletes, PendingPDelete::callback, error);
		WorterbuchClientImpl.failAll(this.pendingPGets, PendingPGet::callback, error);

		this.pendingLostLocks.clear();
	}

	/**
	 * Removes and fails every entry. An entry is only ever removed by the thread
	 * that completes it, so entries added concurrently are never lost.
	 */
	private static <P> void failAll(final Map<Long, P> pending, final Function<P, CompletableFuture<?>> callback,
			final Throwable error) {
		for (final var it = pending.values().iterator(); it.hasNext();) {
			final var p = it.next();
			it.remove();
			callback.apply(p).completeExceptionally(error);
		}
	}

	@Override
	public Future<Void> set(final String key, final Object value) {
		final var tid = this.acquireTid();
		final var fut = new CompletableFuture<Response<Void>>();
		final var msg = MessageBuilder.setMessage(tid, key, value);
		final var json = this.messageSerde.serializeMessage(msg);
		this.pendingAcks.put(tid, new PendingAck(msg, fut));
		this.sendMessage(json);
		return new Future<>(fut, tid);
	}

	@Override
	public Future<Void> publish(final String key, final Object value) {
		final var tid = this.acquireTid();
		final var fut = new CompletableFuture<Response<Void>>();
		final var msg = MessageBuilder.publishMessage(tid, key, value);
		final var json = this.messageSerde.serializeMessage(msg);
		this.pendingAcks.put(tid, new PendingAck(msg, fut));
		this.sendMessage(json);
		return new Future<>(fut, tid);
	}

	@Override
	public Future<Void> initPubStream(final String key) {
		final var tid = this.acquireTid();
		final var fut = new CompletableFuture<Response<Void>>();
		final var msg = MessageBuilder.sPubInitMessage(tid, key);
		final var json = this.messageSerde.serializeMessage(msg);
		this.pendingAcks.put(tid, new PendingAck(msg, fut));
		this.sendMessage(json);
		return new Future<>(fut, tid);
	}

	@Override
	public Future<Void> streamPub(final long transactionId, final Object value) {
		final var fut = new CompletableFuture<Response<Void>>();
		final var msg = MessageBuilder.sPubMessage(transactionId, value);
		final var json = this.messageSerde.serializeMessage(msg);
		this.pendingAcks.put(transactionId, new PendingAck(msg, fut));
		this.sendMessage(json);
		return new Future<>(fut, transactionId);
	}

	@Override
	public <T> Future<T> get(final String key, final TypeReference<T> type) {
		return this.get(key, TypeFactory.defaultInstance().constructType(type));
	}

	@Override
	public <T> Future<T> get(final String key, final Class<T> type) {
		return this.get(key, (Type) type);
	}

	private <T> Future<T> get(final String key, final Type type) {
		final var tid = this.acquireTid();
		final var fut = new CompletableFuture<Response<T>>();
		final var msg = MessageBuilder.getMessage(tid, key);
		final var json = this.messageSerde.serializeMessage(msg);
		this.pendingGets.put(tid, new PendingGet<>(msg, fut, type));
		this.sendMessage(json);
		return new Future<>(fut, tid);
	}

	@Override
	public <T> Future<List<TypedKeyValuePair<T>>> pGet(final String pattern, final TypeReference<T> type) {
		return this.pGet(pattern, TypeFactory.defaultInstance().constructType(type));
	}

	@Override
	public <T> Future<List<TypedKeyValuePair<T>>> pGet(final String pattern, final Class<T> type) {
		return this.pGet(pattern, (Type) type);
	}

	private <T> Future<List<TypedKeyValuePair<T>>> pGet(final String pattern, final Type type) {
		final var tid = this.acquireTid();
		final var fut = new CompletableFuture<Response<List<TypedKeyValuePair<T>>>>();
		final var msg = MessageBuilder.pGetMessage(tid, pattern);
		final var json = this.messageSerde.serializeMessage(msg);
		this.pendingPGets.put(tid, new PendingPGet<>(msg, fut, type));
		this.sendMessage(json);
		return new Future<>(fut, tid);
	}

	@Override
	public <T> Future<T> delete(final String key, final TypeReference<T> type) {
		return this.delete(key, TypeFactory.defaultInstance().constructType(type));
	}

	@Override
	public <T> Future<T> delete(final String key, final Class<T> type) {
		return this.delete(key, (Type) type);
	}

	private <T> Future<T> delete(final String key, final Type type) {
		final var tid = this.acquireTid();
		final var fut = new CompletableFuture<Response<T>>();
		final var msg = MessageBuilder.deleteMessage(tid, key);
		final var json = this.messageSerde.serializeMessage(msg);
		this.pendingDeletes.put(tid, new PendingDelete<>(msg, fut, type));
		this.sendMessage(json);
		return new Future<>(fut, tid);
	}

	@Override
	public Future<Void> delete(final String key) {
		final var tid = this.acquireTid();
		final var fut = new CompletableFuture<Response<Void>>();
		final var msg = MessageBuilder.deleteMessage(tid, key);
		final var json = this.messageSerde.serializeMessage(msg);
		this.pendingDeletes.put(tid, new PendingDelete<>(msg, fut, null));
		this.sendMessage(json);
		return new Future<>(fut, tid);
	}

	@Override
	public <T> Future<List<TypedKeyValuePair<T>>> pDelete(final String pattern, final TypeReference<T> type) {
		return this.pDelete(pattern, TypeFactory.defaultInstance().constructType(type));
	}

	@Override
	public <T> Future<List<TypedKeyValuePair<T>>> pDelete(final String pattern, final Class<T> type) {
		return this.pDelete(pattern, (Type) type);
	}

	private <T> Future<List<TypedKeyValuePair<T>>> pDelete(final String pattern, final Type type) {
		final var tid = this.acquireTid();
		final var fut = new CompletableFuture<Response<List<TypedKeyValuePair<T>>>>();
		final var msg = MessageBuilder.pDeleteMessage(tid, pattern, false);
		final var json = this.messageSerde.serializeMessage(msg);
		this.pendingPDeletes.put(tid, new PendingPDelete<>(msg, fut, type));
		this.sendMessage(json);
		return new Future<>(fut, tid);
	}

	@Override
	public Future<Void> pDelete(final String pattern) {
		final var tid = this.acquireTid();
		final var fut = new CompletableFuture<Response<List<TypedKeyValuePair<Void>>>>();
		final var msg = MessageBuilder.pDeleteMessage(tid, pattern, true);
		final var json = this.messageSerde.serializeMessage(msg);
		this.pendingPDeletes.put(tid, new PendingPDelete<>(msg, fut, null));
		this.sendMessage(json);
		final Function<Response<List<TypedKeyValuePair<Void>>>, Response<Void>> map = r -> {
			if (r instanceof final Error err) {
				return new Error<>(err.err());
			} else if (r instanceof Ok) {
				return new Ok<>(null);
			} else {
				throw new IllegalStateException("unknown response type: " + r);
			}
		};
		return new Future<>(fut.thenApply(map), tid);
	}

	@Override
	public Future<List<String>> ls(final String parent) {
		final var tid = this.acquireTid();
		final var fut = new CompletableFuture<Response<List<String>>>();
		final var msg = MessageBuilder.lsMessage(tid, parent);
		final var json = this.messageSerde.serializeMessage(msg);
		this.pendingLss.put(tid, new PendingLs(msg, fut));
		this.sendMessage(json);
		return new Future<>(fut, tid);
	}

	@Override
	public Future<List<String>> pLs(final String parentPattern) {
		final var tid = this.acquireTid();
		final var fut = new CompletableFuture<Response<List<String>>>();
		final var msg = MessageBuilder.pLsMessage(tid, parentPattern);
		final var json = this.messageSerde.serializeMessage(msg);
		this.pendingLss.put(tid, new PendingLs(msg, fut));
		this.sendMessage(json);
		return new Future<>(fut, tid);
	}

	@Override
	public <T> Future<Void> subscribe(final String key, final boolean unique, final boolean liveOnly,
			final TypeReference<T> type, final Consumer<Optional<T>> callback) {
		return this.subscribe(key, unique, liveOnly, TypeFactory.defaultInstance().constructType(type), callback);
	}

	@Override
	public <T> Future<Void> subscribe(final String key, final boolean unique, final boolean liveOnly,
			final Class<T> type, final Consumer<Optional<T>> callback) {
		return this.subscribe(key, unique, liveOnly, (Type) type, callback);

	}

	private <T> Future<Void> subscribe(final String key, final boolean unique, final boolean liveOnly, final Type type,
			final Consumer<Optional<T>> callback) {
		final var tid = this.acquireTid();
		final var fut = new CompletableFuture<Response<Void>>();
		final var msg = MessageBuilder.subscribeMessage(tid, key, unique, liveOnly);
		final var json = this.messageSerde.serializeMessage(msg);
		this.pendingAcks.put(tid, new PendingAck(msg, fut));
		this.subscriptions.put(tid, new Subscription<>(msg, callback, type));
		this.sendMessage(json);
		return new Future<>(fut, tid);
	}

	@Override
	public <T> Future<Void> pSubscribe(final String pattern, final boolean unique, final boolean liveOnly,
			final Optional<Long> aggregateEvents, final TypeReference<T> type,
			final Consumer<TypedPStateEvent<T>> callback) {
		return this.pSubscribe(pattern, unique, liveOnly, aggregateEvents,
				TypeFactory.defaultInstance().constructType(type), callback);
	}

	@Override
	public <T> Future<Void> pSubscribe(final String pattern, final boolean unique, final boolean liveOnly,
			final Optional<Long> aggregateEvents, final Class<T> type, final Consumer<TypedPStateEvent<T>> callback) {
		return this.pSubscribe(pattern, unique, liveOnly, aggregateEvents, (Type) type, callback);
	}

	private <T> Future<Void> pSubscribe(final String pattern, final boolean unique, final boolean liveOnly,
			final Optional<Long> aggregateEvents, final Type type, final Consumer<TypedPStateEvent<T>> callback) {
		final var tid = this.acquireTid();
		final var fut = new CompletableFuture<Response<Void>>();
		final var msg = MessageBuilder.pSubscribeMessage(tid, pattern, unique, liveOnly, aggregateEvents);
		final var json = this.messageSerde.serializeMessage(msg);
		this.pendingAcks.put(tid, new PendingAck(msg, fut));
		this.pSubscriptions.put(tid, new PSubscription<>(msg, callback, type));
		this.sendMessage(json);
		return new Future<>(fut, tid);
	}

	@Override
	public Future<Void> unsubscribe(final long transactionId) {
		final var fut = new CompletableFuture<Response<Void>>();
		final var msg = MessageBuilder.unsubscribeMessage(transactionId);
		final var json = this.messageSerde.serializeMessage(msg);
		this.pendingAcks.put(transactionId, new PendingAck(msg, fut));
		this.sendMessage(json);
		return new Future<>(fut, transactionId);
	}

	@Override
	public Future<Void> subscribeLs(final String parent, final Consumer<List<String>> callback) {
		final var tid = this.acquireTid();
		final var fut = new CompletableFuture<Response<Void>>();
		final var msg = MessageBuilder.subscribeLsMessage(tid, parent);
		final var json = this.messageSerde.serializeMessage(msg);
		this.pendingAcks.put(tid, new PendingAck(msg, fut));
		this.lsSubscriptions.put(tid, new LsSubscription(msg, callback));
		this.sendMessage(json);
		return new Future<>(fut, tid);
	}

	@Override
	public Future<Void> unsubscribeLs(final long transactionId) {
		final var fut = new CompletableFuture<Response<Void>>();
		final var msg = MessageBuilder.unsubscribeLsMessage(transactionId);
		final var json = this.messageSerde.serializeMessage(msg);
		this.pendingAcks.put(transactionId, new PendingAck(msg, fut));
		this.sendMessage(json);
		return new Future<>(fut, transactionId);
	}

	@Override
	public <T> Future<Void> cSet(final String key, final T value, final long version) {
		final var tid = this.acquireTid();
		final var fut = new CompletableFuture<Response<Void>>();
		final var msg = MessageBuilder.cSetMessage(tid, key, value, version);
		final var json = this.messageSerde.serializeMessage(msg);
		this.pendingAcks.put(tid, new PendingAck(msg, fut));
		this.sendMessage(json);
		return new Future<>(fut, tid);
	}

	@Override
	public <T> Future<Tuple<T, Long>> cGet(final String key, final TypeReference<T> type) {
		return this.cGet(key, TypeFactory.defaultInstance().constructType(type));
	}

	@Override
	public <T> Future<Tuple<T, Long>> cGet(final String key, final Class<T> type) {
		return this.cGet(key, (Type) type);
	}

	private <T> Future<Tuple<T, Long>> cGet(final String key, final Type type) {
		final var tid = this.acquireTid();
		final var fut = new CompletableFuture<Response<Tuple<T, Long>>>();
		final var msg = MessageBuilder.cGetMessage(tid, key);
		final var json = this.messageSerde.serializeMessage(msg);
		this.pendingCGets.put(tid, new PendingCGet<>(msg, fut, type));
		this.sendMessage(json);
		return new Future<>(fut, tid);
	}

	@Override
	public <T, V> boolean update(final String key, final Function<Optional<T>, V> transform,
			final TypeReference<T> type) {
		return this.update(key, transform, TypeFactory.defaultInstance().constructType(type));
	}

	@Override
	public <T, V> boolean update(final String key, final Function<Optional<T>, V> transform, final Class<T> type) {
		return this.update(key, transform, (Type) type);
	}

	private <T, V> boolean update(final String key, final Function<Optional<T>, V> transform, final Type type) {

		final var attempts = 100;

		try {
			for (var i = 0; i < attempts; i++) {
				if (this.tryUpdate(key, transform, type)) {
					return true;
				}
			}

		} catch (InterruptedException | TimeoutException e) {
			this.onError.accept(new ConnectionError("Error while trying to update compare-and-swap value", e));
			return false;
		} catch (final WorterbuchException e) {
			this.onError.accept(e);
			return false;
		}

		WorterbuchClientImpl.log.error("Unsuccessfully tried to update {} {} times, giving up.", key, attempts);
		return false;
	}

	@Override
	public <T> boolean update(final String key, final Consumer<T> update, final TypeReference<T> type) {
		return this.update(key, update, TypeFactory.defaultInstance().constructType(type));
	}

	@Override
	public <T> boolean update(final String key, final Consumer<T> update, final Class<T> type) {
		return this.update(key, update, (Type) type);
	}

	private <T> boolean update(final String key, final Consumer<T> update, final Type type) {

		return this.<T, T>update(key, mi -> {
			final var i = mi.orElseGet(() -> TypeUtil.instantiate(type));
			update.accept(i);
			return i;
		}, type);

	}

	@Override
	public Future<Void> lock(final String key, final Runnable onLockLost) {
		final var tid = this.acquireTid();
		final var fut = new CompletableFuture<Response<Void>>();
		final var msg = MessageBuilder.lockMessage(tid, key);
		final var json = this.messageSerde.serializeMessage(msg);
		this.pendingLocks.put(tid, new PendingLock(msg, fut, key, onLockLost));
		this.sendMessage(json);
		return new Future<>(fut, tid);
	}

	@Override
	public Future<Void> acquireLock(final String key, final Runnable onLockLost) {
		final var tid = this.acquireTid();
		final var fut = new CompletableFuture<Response<Void>>();
		final var msg = MessageBuilder.acquireLockMessage(tid, key);
		final var json = this.messageSerde.serializeMessage(msg);
		this.pendingLocks.put(tid, new PendingLock(msg, fut, key, onLockLost));
		this.sendMessage(json);
		return new Future<>(fut, tid);
	}

	@Override
	public Future<Void> releaseLock(final String key) {
		this.pendingLostLocks.released(key);
		final var tid = this.acquireTid();
		final var fut = new CompletableFuture<Response<Void>>();
		final var msg = MessageBuilder.releaseLockMessage(tid, key);
		final var json = this.messageSerde.serializeMessage(msg);
		this.pendingAcks.put(tid, new PendingAck(msg, fut));
		this.sendMessage(json);
		return new Future<>(fut, tid);
	}

	@Override
	public Future<List<String>> getGraveGoods() {
		return this.get("$SYS/clients/" + this.getClientId() + "/graveGoods", new TypeReference<List<String>>() {
		});
	}

	@Override
	public Future<List<KeyValuePair>> getLastWill() {
		return this.get("$SYS/clients/" + this.getClientId() + "/lastWill", new TypeReference<List<KeyValuePair>>() {
		});
	}

	@Override
	public Future<Void> setGraveGoods(final List<String> graveGoods) {
		return this.cSet("$SYS/clients/" + this.getClientId() + "/graveGoods", graveGoods, 0);
	}

	@Override
	public Future<Void> setLastWill(final List<KeyValuePair> lastWill) {
		return this.cSet("$SYS/clients/" + this.getClientId() + "/lastWill", lastWill, 0);
	}

	@Override
	public void updateGraveGoods(final Consumer<List<String>> update) {
		this.update("$SYS/clients/" + this.getClientId() + "/graveGoods", update, new TypeReference<List<String>>() {
		});
	}

	@Override
	public void updateLastWill(final Consumer<List<KeyValuePair>> update) {
		this.update("$SYS/clients/" + this.getClientId() + "/lastWill", update,
				new TypeReference<List<KeyValuePair>>() {
				});
	}

	@Override
	public Future<Void> setClientName(final String name) {
		return this.set("$SYS/clients/" + this.getClientId() + "/clientName", name);
	}

	@Override
	@SuppressFBWarnings(value = "EI_EXPOSE_REP")
	public ObjectMapper getObjectMapper() {
		return this.objectMapper;
	}

	@Override
	public String getClientId() {
		return this.clientId;
	}

	private long acquireTid() {
		final var nextTid = this.transactionId.incrementAndGet();
		return nextTid;
	}

	private <T, V> boolean tryUpdate(final String key, final Function<Optional<T>, V> transform, final Type type)
			throws ConnectionError, InterruptedException, TimeoutException, WorterbuchError {

		@SuppressWarnings("unchecked")
		final var cached = (Tuple<T, Long>) this.casCache.get(key);

		if (cached != null) {
			// value is cached

			try {
				@SuppressWarnings("unchecked")
				final var cloned = (T) this.objectMapper.treeToValue(this.objectMapper.valueToTree(cached.first()),
						cached.first().getClass());
				final var value = Optional.ofNullable(cloned);
				final var version = cached.second();
				final var newValue = transform.apply(value);
				final var set = this.cSet(key, newValue, version).await(Duration.ofSeconds(5));

				return this.evalUpdate(set, key, newValue, version + 1);
			} catch (JsonProcessingException | IllegalArgumentException | WorterbuchError e) {
				// cached object is corrupt, proceed to fetch it new
			}
		}

		final var get = this.<T>cGet(key, type).await(Duration.ofSeconds(5));

		if (get instanceof final Ok<Tuple<T, Long>> ok) {

			// value exists

			final var value = Optional.ofNullable(ok.value().first());
			final var version = ok.value().second();
			final var newValue = transform.apply(value);

			final var set = this.cSet(key, newValue, version).await(Duration.ofSeconds(5));

			return this.evalUpdate(set, key, newValue, version + 1);

		} else if (get instanceof final Error error) {

			if (error.err().getErrorCode() == ErrorCode.NoSuchValue) {

				// value does not exist

				final var value = Optional.<T>empty();
				final var version = 0L;
				final var newValue = transform.apply(value);

				final var set = this.cSet(key, newValue, version).await(Duration.ofSeconds(5));

				return this.evalUpdate(set, key, newValue, version + 1);
			}

			throw new WorterbuchError(error.err());

		} else {
			throw new IllegalStateException();
		}

	}

	private <T, V> boolean evalUpdate(final Response<Void> set, final String key, final Object newValue,
			final Long newVersion) throws InterruptedException, ConnectionError, WorterbuchError {

		if (set instanceof Ok) {

			// set succeeded

			this.casCache.put(key, new Tuple<>(newValue, newVersion));

			return true;

		} else if (set instanceof final Error error) {

			if (error.err().getErrorCode() == ErrorCode.CasVersionMismatch) {

				// value was updated in the meantime

				this.casCache.remove(key);
				return false;

			}

			throw new WorterbuchError(error.err());

		} else {
			throw new IllegalStateException();
		}
	}

	public Future<Void> switchProtocol(final int protoVersion) {
		final var tid = 0L;
		final var fut = new CompletableFuture<Response<Void>>();
		final var msg = MessageBuilder.switchProtocolMessage(protoVersion);
		final var json = this.messageSerde.serializeMessage(msg);
		this.pendingAcks.put(tid, new PendingAck(msg, fut));
		this.sendMessage(json);
		return new Future<>(fut, tid);
	}

	public Future<Void> authorize(final String authToken) {
		final var tid = 0L;
		final var fut = new CompletableFuture<Response<Void>>();
		final var msg = MessageBuilder.authorizationMessage(authToken);
		final var json = this.messageSerde.serializeMessage(msg);
		this.pendingAuth.set(new PendingAuth(msg, fut));
		this.sendMessage(json);
		return new Future<>(fut, tid);
	}

	public void start(final Consumer<Welcome> onWelcome) {
		this.onWelcome.set(onWelcome);
	}

	public void messageReceived(final String message) throws UnhandledCallbackException {

		JsonNode parent;

		try {
			parent = this.objectMapper.readTree(message);

			final var authContainer = parent.get("authorized");
			if (authContainer != null) {

				final var pending = this.pendingAuth.getAndSet(null);
				if (pending != null) {
					pending.callback().complete(new Ok<>(null));
				}

				return;
			}

			final var ackContainer = parent.get("ack");
			if (ackContainer != null) {

				final var transactionId = ackContainer.get("transactionId").asLong();

				{
					final var pending = this.pendingAcks.remove(transactionId);
					if (pending != null) {
						pending.callback().complete(new Ok<>(null));
					}
				}

				{
					final var pending = this.pendingLocks.remove(transactionId);
					if (pending != null) {
						final var onLockLost = pending.onLockLost();
						if (onLockLost != null) {
							final var key = pending.key();
							this.pendingLostLocks.register(transactionId, key, onLockLost);
						}
						pending.callback().complete(new Ok<>(null));
					}
				}

				return;
			}

			final var errContainer = parent.get("err");
			if (errContainer != null) {
				try {
					final var err = this.objectMapper.readValue(errContainer.toString(), Err.class);
					final var transactionId = err.getTransactionId();
					var handled = false;

					if (err.getErrorCode() == ErrorCode.LockLost) {
						final var callback = this.pendingLostLocks.lost(transactionId);
						if (callback != null) {
							handled = true;
							this.executor().execute(callback);
						}
					}

					final var pendingAck = this.pendingAcks.remove(transactionId);
					if (pendingAck != null) {
						handled = true;
						pendingAck.callback().complete(new Error<>(err));
					}

					final var pendingLock = this.pendingLocks.remove(transactionId);
					if (pendingLock != null) {
						handled = true;
						pendingLock.callback().complete(new Error<>(err));
					}

					final var pendingGet = this.pendingGets.remove(transactionId);
					if (pendingGet != null) {
						handled = true;
						pendingGet.callback().complete(new Error<>(err));
					}

					final var pendingCGet = this.pendingCGets.remove(transactionId);
					if (pendingCGet != null) {
						handled = true;
						pendingCGet.callback().complete(new Error<>(err));
					}

					final var pendingPGet = this.pendingPGets.remove(transactionId);
					if (pendingPGet != null) {
						handled = true;
						pendingPGet.callback().complete(new Error<>(err));
					}

					final var pendingDelete = this.pendingDeletes.remove(transactionId);
					if (pendingDelete != null) {
						handled = true;
						pendingDelete.callback().complete(new Error<>(err));
					}

					final var pendingPDelete = this.pendingPDeletes.remove(transactionId);
					if (pendingPDelete != null) {
						handled = true;
						pendingPDelete.callback().complete(new Error<>(err));
					}

					final var pendingLs = this.pendingLss.remove(transactionId);
					if (pendingLs != null) {
						handled = true;
						pendingLs.callback().complete(new Error<>(err));
					}

					if (!handled) {
						WorterbuchClientImpl.log.error("Received error message from server: '{}'", err);
						this.onError.accept(new WorterbuchError(err));
					}

				} catch (final JsonProcessingException e) {
					WorterbuchClientImpl.log.error("Could not deserialize JSON '{}': {}", errContainer, e.getMessage());
				}
				return;
			}

			final var wcContainer = parent.get("welcome");
			if (wcContainer != null) {
				try {
					final var welcome = this.objectMapper.readValue(wcContainer.toString(), Welcome.class);
					WorterbuchClientImpl.log.info("Received welcome message.");
					final var onWelcome = this.onWelcome.getAndSet(null);
					if (onWelcome != null) {
						onWelcome.accept(welcome);
					}
				} catch (final JsonProcessingException e) {
					this.onError.accept(new InvalidServerResponse("error deserializing welcome message", e));
				}
				return;
			}

			final var stateContainer = parent.get("state");
			if (stateContainer != null) {
				final var transactionId = stateContainer.get("transactionId").asLong();

				final var valueContainer = stateContainer.get("value");
				final var deletedContainer = stateContainer.get("deleted");

				final var typeFactory = this.objectMapper.getTypeFactory();

				final var pendingGet = this.pendingGets.remove(transactionId);
				this.deliverPendingGet(pendingGet, valueContainer, typeFactory);

				final var pendingDelete = this.pendingDeletes.remove(transactionId);
				this.deliverPendingDelete(pendingDelete, deletedContainer, typeFactory);

				final var subscription = this.subscriptions.get(transactionId);
				this.deliverSubscription(subscription, valueContainer, deletedContainer, typeFactory);

				return;
			}

			final var cStateContainer = parent.get("cState");
			if (cStateContainer != null) {
				final var transactionId = cStateContainer.get("transactionId").asLong();

				final var valueContainer = cStateContainer.get("value");
				final var versionContainer = cStateContainer.get("version");

				final var typeFactory = this.objectMapper.getTypeFactory();

				final var pendingCGet = this.pendingCGets.remove(transactionId);
				this.deliverPendingCGet(pendingCGet, valueContainer, versionContainer, typeFactory);

				return;
			}

			final var pStateContainer = parent.get("pState");
			if (pStateContainer != null) {
				final var transactionId = pStateContainer.get("transactionId").asLong();

				final var kvpsContainer = pStateContainer.get("keyValuePairs");
				final var deletedContainer = pStateContainer.get("deleted");

				final var typeFactory = this.objectMapper.getTypeFactory();

				final var pendingPGet = this.pendingPGets.remove(transactionId);
				this.deliverPendingPGet(pendingPGet, kvpsContainer, typeFactory);

				final var pendingPDelete = this.pendingPDeletes.remove(transactionId);
				this.deliverPendingPDelete(pendingPDelete, deletedContainer, typeFactory);

				final var pSubscription = this.pSubscriptions.get(transactionId);
				this.deliverPSubscription(pSubscription, kvpsContainer, deletedContainer, typeFactory);

				return;
			}

			final var lsContainer = parent.get("lsState");
			if (lsContainer != null) {
				final var transactionId = lsContainer.get("transactionId").asLong();

				final var pendingLs = this.pendingLss.remove(transactionId);
				final var lsSubscription = this.lsSubscriptions.get(transactionId);

				final var childrenContainer = lsContainer.get("children");

				try {
					final var children = this.objectMapper.readValue(childrenContainer.toString(),
							new TypeReference<List<String>>() {
							});

					if (pendingLs != null) {
						pendingLs.callback().complete(new Ok<>(children));
					}

					if (lsSubscription != null) {
						lsSubscription.callback().accept(children);
					}
				} catch (final JsonProcessingException e) {

					WorterbuchClientImpl.log.error("Could not deserialize JSON '{}': {}", childrenContainer,
							e.getMessage());

					if (pendingLs != null) {
						pendingLs.callback().completeExceptionally(new InvalidServerResponse());
					}

					if (lsSubscription != null) {
						lsSubscription.callback().accept(Collections.emptyList());
					}
				}

				return;
			}

		} catch (final JsonProcessingException e) {
			WorterbuchClientImpl.log.error("Received invalid JSON message: '{}'", message);
		} catch (final Throwable e) {
			throw new UnhandledCallbackException(e);
		}
	}

	private <T> void deliverPendingGet(final PendingGet<T> pendingGet, final JsonNode valueContainer,
			final TypeFactory typeFactory) {
		if (pendingGet != null) {
			if (valueContainer != null) {
				final var kvpType = typeFactory.constructType(pendingGet.type());
				try {
					final var value = this.objectMapper.<T>readValue(valueContainer.toString(), kvpType);
					pendingGet.callback().complete(new Ok<>(value));
				} catch (final JsonProcessingException e) {
					WorterbuchClientImpl.log.error("Could not deserialize JSON '{}': {}", valueContainer,
							e.getMessage());
					pendingGet.callback().completeExceptionally(e);
				}
			} else {
				pendingGet.callback().completeExceptionally(new InvalidServerResponse());
			}
		}
	}

	private <T> void deliverPendingCGet(final PendingCGet<T> pendingCGet, final JsonNode valueContainer,
			final JsonNode versionContainer, final TypeFactory typeFactory) {
		if ((pendingCGet != null) && (versionContainer != null)) {
			if (valueContainer != null) {
				final var kvpType = typeFactory.constructType(pendingCGet.type());
				try {
					final var value = this.objectMapper.<T>readValue(valueContainer.toString(), kvpType);
					final var version = this.objectMapper.readValue(versionContainer.toString(), Long.class);
					pendingCGet.callback().complete(new Ok<>(new Tuple<>(value, version)));
				} catch (final JsonProcessingException e) {
					WorterbuchClientImpl.log.error("Could not deserialize JSON '{}': {}", valueContainer,
							e.getMessage());
					pendingCGet.callback().completeExceptionally(e);
				}
			} else {
				pendingCGet.callback().completeExceptionally(new InvalidServerResponse());
			}
		}
	}

	private <T> void deliverPendingDelete(final PendingDelete<T> pendingDelete, final JsonNode deletedContainer,
			final TypeFactory typeFactory) {
		if (pendingDelete != null) {
			if (deletedContainer != null) {

				if (pendingDelete.type() == null) {
					pendingDelete.callback().complete(new Ok<>(null));
				} else {
					final var kvpType = typeFactory.constructType(pendingDelete.type());
					try {
						final var value = this.objectMapper.<T>readValue(deletedContainer.toString(), kvpType);
						pendingDelete.callback().complete(new Ok<>(value));
					} catch (final JsonProcessingException e) {
						WorterbuchClientImpl.log.error("Could not deserialize JSON '{}': {}", deletedContainer,
								e.getMessage());
						pendingDelete.callback().completeExceptionally(e);
					}
				}
			} else {
				pendingDelete.callback().completeExceptionally(new InvalidServerResponse());
			}
		}
	}

	private <T> void deliverSubscription(final Subscription<T> subscription, final JsonNode valueContainer,
			final JsonNode deletedContainer, final TypeFactory typeFactory) {
		if (subscription != null) {
			final var kvpType = typeFactory.constructType(subscription.type());
			if (valueContainer != null) {
				try {
					final var value = this.objectMapper.<T>readValue(valueContainer.toString(), kvpType);
					subscription.callback().accept(Optional.ofNullable(value));
				} catch (final JsonProcessingException e) {
					WorterbuchClientImpl.log.error("Could not deserialize JSON '{}': {}", valueContainer,
							e.getMessage());
					subscription.callback().accept(Optional.empty());
				}
			} else {
				subscription.callback().accept(Optional.empty());
			}
		}
	}

	private <T> void deliverPendingPGet(final PendingPGet<T> pendingPGet, final JsonNode kvpsContainer,
			final TypeFactory typeFactory) {
		if (pendingPGet != null) {
			if (kvpsContainer != null) {
				final var valueType = typeFactory.constructParametricType(TypedKeyValuePair.class,
						typeFactory.constructType(pendingPGet.type()));
				final var kvpsType = typeFactory.constructParametricType(List.class, valueType);
				try {
					final List<TypedKeyValuePair<T>> kvps = this.objectMapper.readValue(kvpsContainer.toString(),
							kvpsType);
					pendingPGet.callback().complete(new Ok<>(kvps));
				} catch (final JsonProcessingException e) {
					WorterbuchClientImpl.log.error("Could not deserialize JSON '{}': {}", kvpsContainer,
							e.getMessage());
					pendingPGet.callback().completeExceptionally(e);
				}
			} else {
				pendingPGet.callback().completeExceptionally(new InvalidServerResponse());
			}
		}
	}

	private <T> void deliverPendingPDelete(final PendingPDelete<T> pendingPDelete, final JsonNode deletedContainer,
			final TypeFactory typeFactory) {
		if (pendingPDelete != null) {
			if (deletedContainer != null) {
				if (pendingPDelete.type() == null) {
					pendingPDelete.callback().complete(new Ok<>(Collections.emptyList()));
				} else {
					final var valueType = typeFactory.constructParametricType(TypedKeyValuePair.class,
							typeFactory.constructType(pendingPDelete.type()));
					final var kvpsType = typeFactory.constructParametricType(List.class, valueType);
					try {
						final List<TypedKeyValuePair<T>> kvps = this.objectMapper.readValue(deletedContainer.toString(),
								kvpsType);
						pendingPDelete.callback().complete(new Ok<>(kvps));
					} catch (final JsonProcessingException e) {
						WorterbuchClientImpl.log.error("Could not deserialize JSON '{}': {}", deletedContainer,
								e.getMessage());
						pendingPDelete.callback().completeExceptionally(e);
					}
				}
			} else {
				pendingPDelete.callback().completeExceptionally(new InvalidServerResponse());
			}
		}
	}

	private <T> void deliverPSubscription(final PSubscription<T> pSubscription, final JsonNode kvpsContainer,
			final JsonNode deletedContainer, final TypeFactory typeFactory) {
		if (pSubscription != null) {
			final var valueType = typeFactory.constructParametricType(TypedKeyValuePair.class,
					typeFactory.constructType(pSubscription.type()));
			final var kvpsType = typeFactory.constructParametricType(List.class, valueType);
			if (kvpsContainer != null) {
				try {
					final List<TypedKeyValuePair<T>> kvps = this.objectMapper.readValue(kvpsContainer.toString(),
							kvpsType);
					final var event = new TypedPStateEvent<>(kvps, null);
					pSubscription.callback().accept(event);
				} catch (final JsonProcessingException e) {
					WorterbuchClientImpl.log.error("Could not deserialize JSON '{}': {}", kvpsContainer,
							e.getMessage());
				}
			} else if (deletedContainer != null) {
				try {
					final List<TypedKeyValuePair<T>> kvps = this.objectMapper.readValue(deletedContainer.toString(),
							kvpsType);
					final var event = new TypedPStateEvent<>(null, kvps);
					pSubscription.callback().accept(event);
				} catch (final JsonProcessingException e) {
					WorterbuchClientImpl.log.error("Could not deserialize JSON '{}': {}", deletedContainer,
							e.getMessage());
				}
			}
		}
	}

	public ExecutorService executor() {
		return this.client.executor();
	}
}
