package run_ffmpeg;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.google.common.collect.ImmutableList;

/**
 * Runs whisper.cpp (whisper-cli.exe), a speech recognition program, to create an .srt file from a .wav file.
 *
 * <p>Supported workflow: transcription. Used by WorkflowStageThread_SubtitleTranscribe. This is the only class that knows
 *  which speech program is in use, so replacing the program means changing only this class and its paths in Common.</p>
 *
 * <p>The subtitles are always in English: other languages are translated.</p>
 *
 * <p>To update whisper.cpp, run tools/update_whisper_cpp.ps1, or "Update whisper.cpp" in the Eclipse External Tools menu.</p>
 */
public class WhisperCPP
{
	/// Logger shared with the caller.
	protected transient Logger log = null ;
	/// Shared helper object: the paths to whisper.cpp and its models, and running commands.
	protected transient Common common = null ;

	/// The time line of one subtitle and the first line of its text. whisper.cpp writes each subtitle on a single line.
	private static final Pattern subtitlePattern = Pattern.compile(
			"(?<start>\\d+:\\d\\d:\\d\\d,\\d{3}) --> (?<end>\\d+:\\d\\d:\\d\\d,\\d{3})(?<lineEnd>\\r?\\n)(?<text>[^\\r\\n]*)" ) ;
	/// The longest time to show a subtitle: this long for each character (slower than normal speech), and at least the minimum.
	private static final long readingMillisPerCharacter = 100 ;
	private static final long minimumReadingMillis = 3000 ;

	/**
	 * @param log Logger to share.
	 * @param common Shared helper object.
	 */
	public WhisperCPP( Logger log, Common common )
	{
		this.log = log ;
		this.common = common ;
	}

	/**
	 * Check that the program and both of its models are present. Not every computer that runs the workflow has them.
	 * @return true if transcription is possible on this computer; false (after logging what is missing) if not.
	 */
	public boolean isInstalled()
	{
		final String[] requiredFiles =
			{
					common.getPathToWhisperCPP(),
					common.getPathToWhisperCPPModel(),
					common.getPathToWhisperCPPVADModel()
			} ;
		for( String requiredFile : requiredFiles )
		{
			if( !common.fileExists( requiredFile ) )
			{
				log.warning( "whisper.cpp is not fully installed; missing file: " + requiredFile ) ;
				return false ;
			}
		}
		return true ;
	}

	/**
	 * Transcribe a .wav file to an .srt file in the same folder: "name.wav" becomes "name.srt", replacing any existing file.
	 * whisper.cpp cannot be relied on to open names with special characters, so callers should use a plain temporary name.
	 * @param wavFile The audio: 16 kHz, 16-bit, as written by Common.extractAudioStreamFromAVFile().
	 * @param isEnglish true if the audio is known to be in English. When false, whisper.cpp detects the language and
	 *  translates to English, which also works for audio that turns out to be English.
	 * @return The .srt file, which is empty if no speech was found; null if whisper.cpp failed.
	 */
	public File transcribeToSRT( final File wavFile, final boolean isEnglish )
	{
		assert( wavFile != null ) ;

		// whisper.cpp adds ".srt" to the output name by itself.
		final String outputNameWithoutExtension = wavFile.getAbsolutePath().replaceFirst( "\\.wav$", "" ) ;
		final File srtFile = new File( outputNameWithoutExtension + ".srt" ) ;

		ImmutableList.Builder< String > whisperCommand = new ImmutableList.Builder< String >() ;
		whisperCommand.add( common.getPathToWhisperCPP() ) ;
		whisperCommand.add( "--model", common.getPathToWhisperCPPModel() ) ;
		if( isEnglish )
		{
			whisperCommand.add( "--language", "en" ) ;
		}
		else
		{
			whisperCommand.add( "--language", "auto", "--translate" ) ;
		}
		// These two settings were chosen by comparing the results with the real subtitles of a movie.
		// Do not use earlier text as a hint for what comes next. With it, whisper can get stuck repeating one line for minutes.
		whisperCommand.add( "--max-context", "0" ) ;
		// Find the speech first and transcribe only that. Without this, whisper invents text for silence and music. A lower
		// detection threshold than the default found no more dialogue, and added wrong text.
		whisperCommand.add( "--vad", "--vad-model", common.getPathToWhisperCPPVADModel() ) ;
		whisperCommand.add( "--output-srt", "--output-file", outputNameWithoutExtension ) ;
		whisperCommand.add( "--file", wavFile.getAbsolutePath() ) ;

		final boolean executeSuccess = common.executeCommand( whisperCommand ) ;
		if( !executeSuccess || !srtFile.exists() )
		{
			log.warning( "Failed to transcribe " + wavFile.getAbsolutePath() ) ;
			return null ;
		}

		try
		{
			final String srtData = Files.readString( srtFile.toPath() ) ;
			Files.writeString( srtFile.toPath(), shortenLongSubtitles( srtData ) ) ;
		}
		catch( IOException theException )
		{
			log.warning( "Unable to process " + srtFile.getAbsolutePath() + ": " + theException.toString() ) ;
			return null ;
		}
		return srtFile ;
	}

	/**
	 * End each subtitle once there has been ample time to read it. whisper.cpp often leaves the last line before a silence on
	 *  the screen until somebody speaks again, which can be more than a minute.
	 * Subtitles are only ever shortened; their start times and text do not change.
	 * @param srtData The contents of an .srt file.
	 * @return The same contents with the end times adjusted.
	 */
	protected static String shortenLongSubtitles( final String srtData )
	{
		final Matcher subtitleMatcher = subtitlePattern.matcher( srtData ) ;
		return subtitleMatcher.replaceAll( subtitle ->
		{
			final long startMillis = toMillis( subtitle.group( "start" ) ) ;
			final long endMillis = toMillis( subtitle.group( "end" ) ) ;
			final long readingMillis = Math.max( minimumReadingMillis, subtitle.group( "text" ).length() * readingMillisPerCharacter ) ;
			final long newEndMillis = Math.min( endMillis, startMillis + readingMillis ) ;

			return Matcher.quoteReplacement( subtitle.group( "start" ) + " --> " + toTimecode( newEndMillis )
				+ subtitle.group( "lineEnd" ) + subtitle.group( "text" ) ) ;
		} ) ;
	}

	/**
	 * @param timecode A time in the form 00:01:02,345 (hours:minutes:seconds,milliseconds).
	 * @return The time in milliseconds.
	 */
	private static long toMillis( final String timecode )
	{
		final String[] parts = timecode.split( "[:,]" ) ;
		return ((Long.parseLong( parts[ 0 ] ) * 60 + Long.parseLong( parts[ 1 ] )) * 60 + Long.parseLong( parts[ 2 ] )) * 1000
				+ Long.parseLong( parts[ 3 ] ) ;
	}

	/**
	 * @param millis A time in milliseconds.
	 * @return The time in the form 00:01:02,345.
	 */
	private static String toTimecode( final long millis )
	{
		return String.format( "%02d:%02d:%02d,%03d", millis / 3600000, (millis / 60000) % 60, (millis / 1000) % 60, millis % 1000 ) ;
	}
}
