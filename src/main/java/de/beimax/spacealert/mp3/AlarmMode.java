/**
 * This file is part of the JSpaceAlertMissionGenerator software.
 * Copyright (C) 2011 Maximilian Kalus
 * See http://www.beimax.de/ and https://github.com/mkalus/JSpaceAlertMissionGenerator
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 **/
package de.beimax.spacealert.mp3;

import java.util.Optional;

/**
 * Background alarm modes played in the gaps between mission events.
 */
public enum AlarmMode {
	/** Cycles through red_alert_0.mp3 .. red_alert_3.mp3 (increasing intensity). */
	NORMAL {
		@Override
		ClipSequence createSequence() {
			return new NormalClipSequence();
		}
	},
	/** Always plays red_alert_2.mp3 so the background alarm stays at one level. */
	FIXED {
		@Override
		ClipSequence createSequence() {
			return () -> Optional.of(FIXED_ALARM_CLIP);
		}
	},
	/** Leaves silence between mission events. */
	NONE {
		@Override
		ClipSequence createSequence() {
			return () -> Optional.empty();
		}
	};

	private static final int NORMAL_ALARM_CLIP_COUNT = 4;
	private static final String FIXED_ALARM_CLIP = "red_alert_2.mp3";

	/**
	 * Parses a CLI alarm option value (case-insensitive).
	 * @param value raw option string ("normal", "fixed", or "none")
	 * @return matching AlarmMode
	 * @throws IllegalArgumentException if value is null or unrecognized
	 */
	public static AlarmMode parse(String value) {
		if (value == null) {
			throw new IllegalArgumentException("Alarm mode must not be null (expected normal, fixed, or none).");
		}
		switch (value.trim().toLowerCase()) {
		case "normal": return NORMAL;
		case "fixed": return FIXED;
		case "none": return NONE;
		default:
			throw new IllegalArgumentException(
					"Unknown alarm mode \"" + value + "\" (expected normal, fixed, or none).");
		}
	}

	/**
	 * Creates a stateful sequence of background clip filenames for one mission export.
	 */
	abstract ClipSequence createSequence();

	/** Stateful source of background alarm clip names (empty Optional means silence). */
	@FunctionalInterface
	interface ClipSequence {
		/** Returns the next alarm clip filename, or {@link Optional#empty()} for silence. */
		Optional<String> nextClip();
	}

	private static final class NormalClipSequence implements ClipSequence {
		private int nextAlertIndex = 0;

		@Override
		public Optional<String> nextClip() {
			String name = "red_alert_" + nextAlertIndex + ".mp3";
			nextAlertIndex = (nextAlertIndex + 1) % NORMAL_ALARM_CLIP_COUNT;
			return Optional.of(name);
		}
	}
}
