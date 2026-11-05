package com.mti.webrtc.sfu.rtc;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs tasks one at a time, in submission order, on a shared pool. Every peer owns one, so all state of a peer is
 * only touched from its executor and needs no locking, while peers still run in parallel.
 */
public final class SerialExecutor implements Executor {

	private static final Logger LOG = LoggerFactory.getLogger(SerialExecutor.class);

	private final Executor delegate;
	private final String name;
	private final Queue<Runnable> tasks = new ConcurrentLinkedQueue<>();
	private final AtomicBoolean scheduled = new AtomicBoolean();

	public SerialExecutor(Executor delegate, String name) {
		this.delegate = delegate;
		this.name = name;
	}

	@Override
	public void execute(Runnable task) {
		tasks.add(task);
		schedule();
	}

	private void schedule() {
		if (scheduled.compareAndSet(false, true)) {
			delegate.execute(this::drain);
		}
	}

	private void drain() {
		try {
			Runnable task;
			while ((task = tasks.poll()) != null) {
				try {
					task.run();
				}
				catch (Throwable t) {
					LOG.error("[{}] task failed", name, t);
				}
			}
		}
		finally {
			scheduled.set(false);
			if (!tasks.isEmpty()) {
				schedule();
			}
		}
	}
}
