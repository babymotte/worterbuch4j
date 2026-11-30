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

import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class ExecUtil {

	private static final Logger log = LoggerFactory.getLogger(ExecUtil.class);

	private ExecUtil() {
	}

	/**
	 * Executes the task on the given executor. If the executor has already been
	 * shut down (i.e. the client is closed), the task is dropped instead of
	 * throwing a {@link RejectedExecutionException} into the calling (I/O) thread.
	 *
	 * @return {@code true} if the task was accepted
	 */
	static boolean tryExecute(final Executor exec, final Runnable task) {
		try {
			exec.execute(task);
			return true;
		} catch (final RejectedExecutionException e) {
			ExecUtil.log.debug("Client executor already shut down, dropping task.");
			return false;
		}
	}
}
