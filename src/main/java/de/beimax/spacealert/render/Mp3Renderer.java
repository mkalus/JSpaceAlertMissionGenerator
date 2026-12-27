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
package de.beimax.spacealert.render;

import java.io.File;
import java.io.IOException;

import de.beimax.spacealert.mission.Mission;
import de.beimax.spacealert.mp3.AlarmMode;
import de.beimax.spacealert.mp3.MP3MissionExporter;
import de.beimax.spacealert.util.Options;

/**
 * @author mkalus
 *
 */
public class Mp3Renderer implements Renderer {

	/* (non-Javadoc)
	 * @see de.beimax.spacealert.render.Renderer#output(de.beimax.spacealert.mission.Mission)
	 */
	public boolean print(Mission mission) {
		// convert output MP3 to play
		Options options = Options.getOptions();
		if (!options.silent) {
			System.out.println("Converting --print MP3 to --play.");
		}
		options.play = true;
		return true;
	}

	/* (non-Javadoc)
	 * @see de.beimax.spacealert.render.Renderer#print(de.beimax.spacealert.mission.Mission)
	 */
	public boolean output(Mission mission) {
		Options options = Options.getOptions();

		// check file name/size
		if (options.outPutfilePrefix == null || options.outPutfilePrefix.isEmpty()) {
			System.out.println("Invalid output file prefix: file prefix is empty.");
			return true;
		}

		// parse alarm mode early so invalid CLI input fails fast
		AlarmMode alarmMode;
		try {
			alarmMode = AlarmMode.parse(options.backgroundAlarm);
		} catch (IllegalArgumentException e) {
			System.out.println("Invalid alarm mode: " + e.getMessage());
			return true;
		}

		// check for clips directory
		if (!options.checkForClipDirectory()) {
			System.out.println("In order to export MP3 files, you need to download a set of MP3 files and save them in a directory named clips (or specified by --clips-folder option) in the same directory as the jar.");
			return true;
		}

		File outFile = new File(options.outPutfilePrefix + ".mp3");
		if (!options.silent) {
			System.out.println("Writing mission MP3 to " + outFile.getPath() + "...");
		}

		MP3MissionExporter exporter = new MP3MissionExporter(alarmMode);
		try {
			exporter.export(mission, outFile);
			if (!options.silent) {
				System.out.println("Finished writing " + outFile.getPath() + ".");
			}
		} catch (IOException e) {
			System.out.println("Error writing MP3 file: " + e.getMessage());
		}
		return true;
	}

	@Override
	public String toString() {
		return "MP3";
	}
}
