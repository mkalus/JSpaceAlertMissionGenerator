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

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.sound.sampled.AudioFormat;

import de.beimax.spacealert.mission.Event;
import de.beimax.spacealert.mission.EventList;
import de.beimax.spacealert.mission.Mission;
import de.beimax.spacealert.util.Options;
import de.sciss.jump3r.lowlevel.LameEncoder;
import javazoom.jl.decoder.Bitstream;
import javazoom.jl.decoder.BitstreamException;
import javazoom.jl.decoder.Decoder;
import javazoom.jl.decoder.DecoderException;
import javazoom.jl.decoder.Header;
import javazoom.jl.decoder.SampleBuffer;

/**
 * Exports a generated mission timeline to a single MP3 file.
 *
 * <p>Audio pipeline: MP3 clips on disk are decoded into raw uncompressed audio (PCM)
 * using JLayer. Those PCM clips are concatenated onto a timeline (with background alarm
 * or silence filling gaps between events, matching MP3Player's stop/restart behavior)
 * and streamed into jump3r's LAME encoder to produce the final MP3 file.
 */
public class MP3MissionExporter {
	private static final Logger logger = Logger.getLogger("MP3MissionExporter");
	static {
		if (Options.getOptions().debug) logger.setLevel(Level.FINEST);
		else logger.setLevel(Level.WARNING);
	}

	/**
	 * Output sample rate in Hz (snapshots per second). All standard English Space Alert
	 * MP3 clips are recorded at 44,100 Hz.
	 */
	private static final int SAMPLE_RATE = 44100;

	/**
	 * Output channel count (2 = stereo, left and right). The standard English clip set
	 * mixes mono voice clips with a stereo red_alert_1.mp3, so mono clips are duplicated
	 * to both channels to give the encoder one consistent format.
	 */
	private static final int CHANNELS = 2;

	/** Each audio sample is a signed 16-bit integer (-32768..32767). */
	private static final int BITS_PER_SAMPLE = 16;
	private static final int BYTES_PER_SAMPLE = BITS_PER_SAMPLE / 8;

	/**
	 * One stereo audio "frame" represents one instant in time across both channels:
	 * 2 channels * 2 bytes/sample = 4 bytes.
	 */
	private static final int BYTES_PER_FRAME = CHANNELS * BYTES_PER_SAMPLE;

	/** Output MP3 constant bitrate (CBR) in kilobits per second. */
	private static final int DEFAULT_BITRATE_KBPS = 128;

	/**
	 * Describes the raw PCM byte layout we pass to LameEncoder:
	 * 44.1 kHz, signed 16-bit integers, stereo interleaved (L, R, L, R...), little-endian.
	 */
	private static final AudioFormat PCM_FORMAT = new AudioFormat(
			AudioFormat.Encoding.PCM_SIGNED,
			SAMPLE_RATE,
			BITS_PER_SAMPLE,
			CHANNELS,
			BYTES_PER_FRAME,
			SAMPLE_RATE,
			false /* little-endian */);

	private final MP3Cache cache;
	private final AlarmMode alarmMode;
	private final int bitRateKbps;

	/**
	 * Decoded PCM bytes per clip filename for the duration of an export.
	 * Heap byte[] is used because LameEncoder.encodeBuffer requires byte[] directly.
	 */
	private final Map<String, byte[]> decodedClipCache = new HashMap<String, byte[]>();

	/**
	 * Creates an exporter using the shared MP3 clip cache and default bitrate.
	 * @param alarmMode validated background alarm mode
	 */
	public MP3MissionExporter(AlarmMode alarmMode) {
		this(MP3Cache.getSingleton(), alarmMode, DEFAULT_BITRATE_KBPS);
	}

	/**
	 * Creates an exporter with explicit cache, alarm mode, and bitrate.
	 * @param cache clip cache to read raw MP3 clips from
	 * @param alarmMode validated background alarm mode
	 * @param bitRateKbps CBR output bitrate in kbps
	 */
	public MP3MissionExporter(MP3Cache cache, AlarmMode alarmMode, int bitRateKbps) {
		this.cache = Objects.requireNonNull(cache, "cache must not be null");
		this.alarmMode = Objects.requireNonNull(alarmMode, "alarmMode must not be null");
		this.bitRateKbps = bitRateKbps;
	}

	/**
	 * Renders the given mission timeline into an MP3 file.
	 * @param mission mission to export
	 * @param outputFile destination MP3 file
	 * @throws IOException if clips cannot be read/decoded or output cannot be written
	 */
	public void export(Mission mission, File outputFile) throws IOException {
		decodedClipCache.clear();
		ensureParentDirectoryExists(outputFile);

		boolean completed = false;
		try (FileOutputStream fos = new FileOutputStream(outputFile);
				ChunkedMp3Writer writer = new ChunkedMp3Writer(fos, bitRateKbps)) {
			writeMissionTimeline(mission, writer, alarmMode.createSequence());
			completed = true;
		} finally {
			// Avoid leaving a truncated/corrupt MP3 behind if anything failed mid-export.
			if (!completed && outputFile.exists()) {
				outputFile.delete();
			}
		}
	}

	private static void ensureParentDirectoryExists(File outputFile) throws IOException {
		// Use getAbsoluteFile() first so bare relative names like "mission.mp3" resolve to
		// the current working directory instead of returning null. A null parent here means
		// outputFile points at a filesystem root such as "/".
		File parent = outputFile.getAbsoluteFile().getParentFile();
		if (parent == null) {
			throw new IOException("Cannot write MP3 file to path without a parent directory: " + outputFile);
		}
		if (!parent.exists() && !parent.mkdirs()) {
			throw new IOException("Could not create output directory: " + parent.getPath());
		}
	}

	private void writeMissionTimeline(Mission mission, ChunkedMp3Writer writer, AlarmMode.ClipSequence alarmClips)
			throws IOException {
		EventList events = mission.getMissionEvents();
		if (events == null || events.getEntrySet().isEmpty()) {
			return;
		}

		Map.Entry<Integer, Event> nextEvent = events.getNextEvent(0);
		while (nextEvent != null) {
			int eventTimeSeconds = nextEvent.getKey();
			Event event = nextEvent.getValue();

			int targetFrame = secondsToFrames(eventTimeSeconds);
			int gapFrames = targetFrame - writer.getFramesWritten();
			if (gapFrames > 0) {
				writeBackground(writer, alarmClips, gapFrames);
			} else if (gapFrames < 0) {
				logger.warning("Event at " + EventList.formatTime(eventTimeSeconds)
						+ " is delayed because previous audio ran "
						+ String.format("%.2f", -gapFrames / (double) SAMPLE_RATE)
						+ "s past its scheduled start; playing immediately.");
			}

			writeEventClips(writer, event);
			nextEvent = events.getNextEvent(eventTimeSeconds + 1);
		}
	}

	private void writeBackground(ChunkedMp3Writer writer, AlarmMode.ClipSequence alarmClips, int gapFrames)
			throws IOException {
		int remainingFrames = gapFrames;
		while (remainingFrames > 0) {
			Optional<String> nextClip = alarmClips.nextClip();
			// Java 8 does not have Optional.ifPresentOrElse, so check isPresent() directly.
			if (!nextClip.isPresent()) {
				writer.writeSilence(remainingFrames);
				return;
			}
			String clipName = nextClip.get();
			byte[] clipPcm;
			try {
				clipPcm = loadAndDecodeClip(clipName);
			} catch (IOException e) {
				// Match real-time playback: if an alarm clip is missing, fall back to silence
				// rather than aborting the entire mission export.
				logger.warning("Background sound unavailable (" + clipName + "): " + e.getMessage());
				writer.writeSilence(remainingFrames);
				return;
			}
			int clipFrames = bytesToFrames(clipPcm.length);
			if (clipFrames == 0) {
				// A zero-length alarm clip would repeat forever without shrinking remainingFrames,
				// so treat it like an unavailable clip and fill the rest of the gap with silence.
				logger.warning("Background sound is empty (" + clipName + "); filling gap with silence.");
				writer.writeSilence(remainingFrames);
				return;
			}
			int framesToWrite = Math.min(remainingFrames, clipFrames);
			writer.writePcm(clipPcm, 0, framesToBytes(framesToWrite));
			remainingFrames -= framesToWrite;
		}
	}

	private void writeEventClips(ChunkedMp3Writer writer, Event event) throws IOException {
		String mp3List = event.getMP3s();
		if (mp3List == null || mp3List.trim().isEmpty()) {
			logger.warning("Empty file list for event: " + event);
			return;
		}

		for (String rawEntry : mp3List.split(",")) {
			String entry = rawEntry.trim();
			if (entry.isEmpty()) {
				throw new IllegalArgumentException("Empty MP3 clip entry in event \"" + event + "\": " + mp3List);
			}

			int colonIdx = entry.indexOf(':');
			if (colonIdx != -1) {
				String file = entry.substring(0, colonIdx).trim();
				int seconds = Integer.parseInt(entry.substring(colonIdx + 1).trim());
				if (seconds > 0) {
					byte[] clipPcm = loadAndDecodeClip(file);
					writer.writeClipLooped(clipPcm, secondsToFrames(seconds));
				}
			} else {
				byte[] clipPcm = loadAndDecodeClip(entry);
				writer.writePcm(clipPcm, 0, clipPcm.length);
			}
		}
	}

	private byte[] loadAndDecodeClip(String file) throws IOException {
		byte[] cached = decodedClipCache.get(file);
		if (cached != null) return cached;

		try (InputStream is = cache.getMP3InputStream(file)) {
			byte[] decoded = decodeToPcm(is, file);
			decodedClipCache.put(file, decoded);
			return decoded;
		}
	}

	/**
	 * Decodes an MP3 stream into 44.1 kHz, 16-bit signed little-endian stereo PCM bytes.
	 * @param mp3Stream input MP3 stream
	 * @param file filename being decoded
	 * @return decoded PCM bytes
	 * @throws IOException if the stream cannot be decoded or uses an unexpected format
	 */
	public static byte[] decodeToPcm(InputStream mp3Stream, String file) throws IOException {
		// JLayer's Bitstream does not implement AutoCloseable, so we close it in finally.
		Bitstream bitstream = new Bitstream(mp3Stream);
		Decoder decoder = new Decoder();
		SampleBuffer outputBuffer = null;
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try {
			Header header;
			while ((header = bitstream.readFrame()) != null) {
				if (outputBuffer == null) {
					int channels = channelCountForMode(header.mode(), file);
					outputBuffer = new SampleBuffer(header.frequency(), channels);
					// Register our SampleBuffer once so Decoder writes into it directly,
					// avoiding a cast from Decoder.decodeFrame's abstract Obuffer return type.
					decoder.setOutputBuffer(outputBuffer);
				}
				decoder.decodeFrame(header, bitstream);
				appendFrameAsStereoPcm(out, outputBuffer, file);
				bitstream.closeFrame();
			}
		} catch (BitstreamException e) {
			throw new IOException("Error reading MP3 clip " + file + ": " + e.getMessage(), e);
		} catch (DecoderException e) {
			throw new IOException("Error decoding MP3 clip " + file + ": " + e.getMessage(), e);
		} finally {
			try {
				bitstream.close();
			} catch (BitstreamException ignored) {}
		}
		return out.toByteArray();
	}

	/** Maps an MP3 header channel mode to 1 (mono) or 2 (stereo), rejecting anything else. */
	private static int channelCountForMode(int mode, String file) throws IOException {
		switch (mode) {
		case Header.SINGLE_CHANNEL:
			return 1;
		case Header.STEREO:
		case Header.JOINT_STEREO:
		case Header.DUAL_CHANNEL:
			return 2;
		default:
			throw new IOException("Unsupported MP3 channel mode " + mode + " in clip " + file);
		}
	}

	/**
	 * Converts one decoded JLayer audio frame (an array of interleaved 16-bit samples)
	 * into stereo little-endian PCM bytes and appends them to {@code out}.
	 */
	private static void appendFrameAsStereoPcm(ByteArrayOutputStream out, SampleBuffer decodedFrame, String file)
			throws IOException {
		int clipSampleRate = decodedFrame.getSampleFrequency();
		if (clipSampleRate != SAMPLE_RATE) {
			throw new IOException("Unsupported sample rate " + clipSampleRate + " Hz in clip " + file
					+ " (expected " + SAMPLE_RATE + " Hz)");
		}

		int sourceChannels = decodedFrame.getChannelCount();
		if (sourceChannels != 1 && sourceChannels != 2) {
			throw new IOException("Unsupported channel count " + sourceChannels + " in clip " + file
					+ " (expected 1 or 2)");
		}

		short[] samples = decodedFrame.getBuffer();
		int sampleCount = decodedFrame.getBufferLength();
		int frameCount = sampleCount / sourceChannels;
		if (frameCount <= 0) return;

		byte[] stereoBytes = new byte[framesToBytes(frameCount)];
		for (int frameIndex = 0; frameIndex < frameCount; frameIndex++) {
			int firstSampleOfFrame = frameIndex * sourceChannels;
			short leftSample = samples[firstSampleOfFrame];
			// Mono clips only have one sample per frame; copy it to both speakers.
			short rightSample = sourceChannels == 2 ? samples[firstSampleOfFrame + 1] : leftSample;
			writeStereoFrame(stereoBytes, framesToBytes(frameIndex), leftSample, rightSample);
		}
		out.write(stereoBytes, 0, stereoBytes.length);
	}

	/** Writes one stereo frame (left 16-bit sample followed by right 16-bit sample). */
	private static void writeStereoFrame(byte[] dst, int byteOffset, short leftSample, short rightSample) {
		writeLittleEndianShort(dst, byteOffset, leftSample);
		writeLittleEndianShort(dst, byteOffset + BYTES_PER_SAMPLE, rightSample);
	}

	/**
	 * Encodes a signed 16-bit sample as two bytes in little-endian order (least-significant
	 * byte first), matching {@link #PCM_FORMAT}.
	 */
	private static void writeLittleEndianShort(byte[] dst, int byteOffset, short sample) {
		dst[byteOffset] = (byte) (sample & 0xFF);
		dst[byteOffset + 1] = (byte) ((sample >> 8) & 0xFF);
	}

	private static int secondsToFrames(int seconds) {
		return seconds * SAMPLE_RATE;
	}

	private static int framesToBytes(int frames) {
		return frames * BYTES_PER_FRAME;
	}

	private static int bytesToFrames(int byteCount) {
		return byteCount / BYTES_PER_FRAME;
	}

	/**
	 * Buffers normalized stereo PCM bytes and feeds fixed-size chunks to jump3r's
	 * {@link LameEncoder}, writing the resulting MP3 bytes to the underlying stream.
	 *
	 * <p>Does not close the wrapped {@link OutputStream}; callers should manage both
	 * streams with cascading try-with-resources so {@link #close()} flushes the final
	 * MP3 bytes before the file stream is closed.
	 */
	private static class ChunkedMp3Writer implements Closeable {
		private final LameEncoder encoder;
		private final OutputStream out;
		private final byte[] pcmBuffer;
		private final byte[] mp3OutputBuffer;
		private final byte[] silenceChunk;
		private int pcmBufferPos;
		private int framesWritten;
		private boolean closed;

		ChunkedMp3Writer(OutputStream out, int bitRateKbps) {
			this.out = out;
			this.encoder = new LameEncoder(
					PCM_FORMAT,
					bitRateKbps,
					LameEncoder.CHANNEL_MODE_JOINT_STEREO,
					LameEncoder.QUALITY_MIDDLE,
					false /* VBR disabled -> constant bitrate */);
			int bufferBytes = alignDownToFrameBoundary(encoder.getPCMBufferSize());
			this.pcmBuffer = new byte[bufferBytes];
			this.mp3OutputBuffer = new byte[encoder.getMP3BufferSize()];
			this.silenceChunk = new byte[bufferBytes]; // zero-initialized bytes represent silence in signed PCM
		}

		/** Rounds a byte count down to a whole number of 4-byte stereo frames. */
		private static int alignDownToFrameBoundary(int byteCount) {
			return (byteCount / BYTES_PER_FRAME) * BYTES_PER_FRAME;
		}

		int getFramesWritten() {
			return framesWritten;
		}

		void writePcm(byte[] src, int offset, int length) throws IOException {
			int remaining = length;
			int srcPos = offset;
			while (remaining > 0) {
				int availableSpace = pcmBuffer.length - pcmBufferPos;
				int bytesToCopy = Math.min(remaining, availableSpace);
				System.arraycopy(src, srcPos, pcmBuffer, pcmBufferPos, bytesToCopy);
				pcmBufferPos += bytesToCopy;
				srcPos += bytesToCopy;
				remaining -= bytesToCopy;
				framesWritten += bytesToFrames(bytesToCopy);
				if (pcmBufferPos == pcmBuffer.length) {
					flushBufferedPcm();
				}
			}
		}

		void writeSilence(int frames) throws IOException {
			int remainingBytes = framesToBytes(frames);
			while (remainingBytes > 0) {
				int chunkBytes = Math.min(remainingBytes, silenceChunk.length);
				writePcm(silenceChunk, 0, chunkBytes);
				remainingBytes -= chunkBytes;
			}
		}

		/**
		 * Amplitude threshold (out of 32,767 for signed 16-bit PCM) below which leading/trailing
		 * samples are treated as MP3 encoder/decoder priming silence and pre-ringing (~-36 dB).
		 */
		private static final int SILENCE_THRESHOLD = 500;

		/** Crossfade duration applied at the loop seam to eliminate clicks and beats. */
		private static final int LOOP_CROSSFADE_MS = 50;

		/**
		 * Writes {@code targetFrames} frames of {@code clipPcm}, repeating seamlessly until
		 * {@code targetFrames} frames have been emitted (truncating if longer). Leading and
		 * trailing near-silence frames (from MP3 priming/padding) are trimmed first, then
		 * an equal-power crossfade blends the clip's end into its start so looped static
		 * like {@code white_noise.mp3} has neither a silent gap nor an audible click/beat.
		 */
		void writeClipLooped(byte[] clipPcm, int targetFrames) throws IOException {
			if (clipPcm.length == 0) {
				writeSilence(targetFrames);
				return;
			}
			FrameRange active = findActiveByteRange(clipPcm);
			byte[] loopPcm = buildSeamlessLoop(clipPcm, active);

			int remainingBytes = framesToBytes(targetFrames);
			while (remainingBytes > 0) {
				int chunkBytes = Math.min(remainingBytes, loopPcm.length);
				writePcm(loopPcm, 0, chunkBytes);
				remainingBytes -= chunkBytes;
			}
		}

		/**
		 * Builds a single loopable PCM buffer by overlapping the last {@code fadeFrames} of
		 * {@code active} with its first {@code fadeFrames}. Uses equal-power ({@code cos}/{@code sin})
		 * weights instead of a linear fade because uncorrelated noise loses 3 dB at the midpoint
		 * of a linear crossfade, which would sound like a rhythmic volume dip on every repeat.
		 */
		private static byte[] buildSeamlessLoop(byte[] pcm, FrameRange active) {
			int activeFrames = bytesToFrames(active.end - active.start);
			int maxFadeFrames = activeFrames / 4;
			int fadeFrames = Math.min((SAMPLE_RATE * LOOP_CROSSFADE_MS) / 1000, maxFadeFrames);
			if (fadeFrames <= 0) {
				byte[] copy = new byte[active.end - active.start];
				System.arraycopy(pcm, active.start, copy, 0, copy.length);
				return copy;
			}

			int loopFrames = activeFrames - fadeFrames;
			byte[] loop = new byte[framesToBytes(loopFrames)];

			// Crossfade region at the start of the loop buffer:
			// blends tail [active.end - fadeBytes .. active.end) out as head [active.start .. +fadeBytes) fades in.
			int tailStartByte = active.end - framesToBytes(fadeFrames);
			for (int i = 0; i < fadeFrames; i++) {
				double angle = (Math.PI / 2.0) * i / fadeFrames;
				double tailWeight = Math.cos(angle);
				double headWeight = Math.sin(angle);

				int headOffset = active.start + framesToBytes(i);
				int tailOffset = tailStartByte + framesToBytes(i);
				int dstOffset = framesToBytes(i);

				short left = blendSample(
						readLittleEndianShort(pcm, tailOffset), tailWeight,
						readLittleEndianShort(pcm, headOffset), headWeight);
				short right = blendSample(
						readLittleEndianShort(pcm, tailOffset + BYTES_PER_SAMPLE), tailWeight,
						readLittleEndianShort(pcm, headOffset + BYTES_PER_SAMPLE), headWeight);
				writeStereoFrame(loop, dstOffset, left, right);
			}

			// Copy the untouched middle portion right after the crossfade region.
			int middleSrcByte = active.start + framesToBytes(fadeFrames);
			int middleDstByte = framesToBytes(fadeFrames);
			int middleLength = framesToBytes(loopFrames - fadeFrames);
			System.arraycopy(pcm, middleSrcByte, loop, middleDstByte, middleLength);
			return loop;
		}

		private static short blendSample(short a, double weightA, short b, double weightB) {
			long mixed = Math.round(a * weightA + b * weightB);
			if (mixed > Short.MAX_VALUE) return Short.MAX_VALUE;
			if (mixed < Short.MIN_VALUE) return Short.MIN_VALUE;
			return (short) mixed;
		}

		/**
		 * Byte offset range within a decoded stereo PCM buffer, using Java's half-open
		 * {@code [start, end)} convention.
		 */
		private static final class FrameRange {
			/** Inclusive byte offset of the first active frame. */
			final int start;
			/** Exclusive byte offset (the first non-active byte after the last active frame). */
			final int end;

			FrameRange(int start, int end) {
				this.start = start;
				this.end = end;
			}
		}

		/**
		 * Returns the active {@link FrameRange} excluding leading/trailing frames whose left
		 * and right samples are both within {@link #SILENCE_THRESHOLD}. Falls back to the
		 * full buffer range if the entire clip is quiet.
		 */
		private static FrameRange findActiveByteRange(byte[] pcm) {
			int frameCount = bytesToFrames(pcm.length);
			int firstActive = 0;
			while (firstActive < frameCount && isSilentFrame(pcm, firstActive)) {
				firstActive++;
			}
			if (firstActive == frameCount) {
				return new FrameRange(0, pcm.length);
			}
			int lastActive = frameCount - 1;
			while (lastActive > firstActive && isSilentFrame(pcm, lastActive)) {
				lastActive--;
			}
			return new FrameRange(framesToBytes(firstActive), framesToBytes(lastActive + 1));
		}

		private static boolean isSilentFrame(byte[] pcm, int frameIndex) {
			int offset = framesToBytes(frameIndex);
			short left = readLittleEndianShort(pcm, offset);
			short right = readLittleEndianShort(pcm, offset + BYTES_PER_SAMPLE);
			return Math.abs(left) <= SILENCE_THRESHOLD && Math.abs(right) <= SILENCE_THRESHOLD;
		}

		private static short readLittleEndianShort(byte[] src, int byteOffset) {
			return (short) ((src[byteOffset] & 0xFF) | (src[byteOffset + 1] << 8));
		}

		private void flushBufferedPcm() throws IOException {
			if (pcmBufferPos == 0) return;
			int encodedBytes = encoder.encodeBuffer(pcmBuffer, 0, pcmBufferPos, mp3OutputBuffer);
			writeEncodedBytes(encodedBytes);
			pcmBufferPos = 0;
		}

		private void writeEncodedBytes(int encodedBytes) throws IOException {
			if (encodedBytes > 0) {
				out.write(mp3OutputBuffer, 0, encodedBytes);
			}
		}

		@Override
		public void close() throws IOException {
			if (closed) return;
			closed = true;
			try {
				flushBufferedPcm();
				// LAME buffers partial audio internally for psychoacoustic lookahead;
				// encodeFinish flushes the remaining MP3 frames at end of stream.
				writeEncodedBytes(encoder.encodeFinish(mp3OutputBuffer));
			} finally {
				encoder.close();
			}
		}
	}
}
