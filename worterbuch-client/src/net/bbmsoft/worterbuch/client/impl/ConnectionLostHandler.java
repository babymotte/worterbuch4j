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

import net.bbmsoft.worterbuch.client.error.WorterbuchException;

/**
 * Notified when a connection is lost for any reason other than the client being
 * closed explicitly.
 */
@FunctionalInterface
public interface ConnectionLostHandler {

	/**
	 * @param code   disconnect code passed on to the user's onDisconnect callback
	 * @param reason human readable reason passed on to the user's onDisconnect
	 *               callback
	 * @param cause  the error that caused the connection loss, or {@code null} if
	 *               the connection was closed regularly
	 */
	void connectionLost(int code, String reason, WorterbuchException cause);
}
