package run_ffmpeg;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.Pair;

import run_ffmpeg.ffmpeg.FFmpeg_ProbeResult;

/**
 * A set of utility methods for reading, comparing and creating SubRip (.srt) subtitle files.
 *
 * <p>Supported workflows:</p>
 * <ul>
 * <li>Subtitles: the writeEmptySRTFile() methods create the "Empty" marker used by the extract and OCR stages and by
 *  PruneSmallSUPFiles.</li>
 * <li>Episode renaming: RenameEpisodesBySRT uses the read and normalize methods to compare subtitle text.</li>
 * </ul>
 */
public class SRTFileUtils
{
	/// Logger shared with the caller.
	protected Logger log = null ;
	/// Shared helper object. Kept for subclasses; not used directly by this class.
	protected Common common = null ;

	/**
	 * @param log Logger to share.
	 * @param common Shared helper object.
	 */
	public SRTFileUtils( Logger log, Common common )
	{
		this.log = log ;
		this.common = common ;
	}

	/**
	 * Return the text, without numbers or times, of the first numMinutes of the srt file.
	 * @param inputFile The srt file, which must exist.
	 * @param numMinutes The number of minutes to read, or -1 for the entire file (or use readSRTFile()).
	 * @return The text associated with the first numMinutes minutes of the srt file or null if a problem occurs.
	 */
	public String getFirstMinutesOfSRTFile( final File inputFile, final int numMinutes )
	{
		assert( inputFile != null ) ;
		assert( inputFile.exists() ) ;

		// MINUTES_IN_MILLIS is the number of milliseconds of the srt file to read.
		// If numMinutes is -1, then read the entire file.
		final long MINUTES_IN_MILLIS = (numMinutes != -1) ? (numMinutes * 60 * 1000) : Long.MAX_VALUE ; // milliseconds

		StringBuilder result = new StringBuilder() ;
		try( BufferedReader reader = new BufferedReader(
				new FileReader( inputFile.getAbsolutePath() ) ) )
		{
			String line = null ;
			//			long currentTimeMillis = 0;

			while( (line = reader.readLine()) != null )
			{
				// Skip blank lines
				if( line.trim().isEmpty() )
				{
					continue ;
				}

				// SRT files are broken into blocks that each look like this:
				// 1 // the segment number
				// 00:00:12,923 --> 00:00:14,987 // start and end time for this subtitle
				// The following takes place between 5 a.m. // subtitle text

				// Check for subtitle number
				// A subtitle's own text is consumed by the inner loop below, so an integer here should be a segment number.
				if( Common.isInteger( line.trim() ) )
				{
					// Got the beginning of a segment
					// Read the timecode line
					final String timecodeLine = reader.readLine() ;
					if( timecodeLine != null )
					{
						final long startTimeMillis = parseTimecode( timecodeLine.split( "-->" )[ 0 ].trim() ) ;

						// If the subtitle starts within the first N minutes
						if( startTimeMillis < MINUTES_IN_MILLIS )
						{
							// Read subtitle text until a blank line
							while( (line = reader.readLine()) != null && !line.trim().isEmpty() )
							{
								result.append( line ).append(" ") ;
							}
							result.append( System.lineSeparator() ) ; // Add a newline after each subtitle
						}
						else
						{
							// Segments are in time order, so nothing after this one can be within the first N minutes.
							break ; 
						} // if( startTimeMillis < 2min )
					} // if( timecodeLine != null )
				} // if( isInteger )
			} // while( line = reader )
		} // try
		catch( Exception theException )
		{
			log.warning( "Exception reading " + inputFile.getAbsolutePath() + ": " + theException.toString() ) ;
			result = null ;
		}
		return (null == result) ? null : result.toString().trim() ;
	}

	/**
	 * Read the input file into memory using the srt parser and normalize it.
	 * @param inputFile The srt file.
	 * @return The normalized text. If the file cannot be read, normalizeSRTData() receives null and fails.
	 */
	public String readAndNormalizeSRTFile( final File inputFile )
	{
		assert( inputFile != null ) ;
		
		final String srtFileData = getFirstMinutesOfSRTFile( inputFile, -1 ) ;
		final String normalizedSRTFileData = normalizeSRTData( srtFileData ) ;

		return normalizedSRTFileData ;
	}

	/**
	 * Read each of the input files into memory using the srt parser and normalize it.
	 * @param inputFiles The srt files. Files that cause an exception are logged and left out of the result.
	 * @return A list of Pairs of the form (srtFile, normalizedSRTFileData).
	 */
	public List< Pair< File, String > > readAndNormalizeSRTFiles( final List< File > inputFiles )
	{
		assert( inputFiles != null ) ;
	
		List< Pair< File, String > > srtFilesAndData = new ArrayList< Pair< File, String > >( );
		for( File inputFile : inputFiles )
		{
			try
			{
				final String srtFileData = getFirstMinutesOfSRTFile( inputFile, -1 ) ;
				final String normalizedSRTFileData = normalizeSRTData( srtFileData ) ;
	
				Pair< File, String > pairInfo = Pair.of( inputFile, normalizedSRTFileData ) ;
				srtFilesAndData.add( pairInfo ) ;
			}
			catch( Exception theException )
			{
				log.warning( "Error reading file " + inputFile.getAbsolutePath() + ": " + theException.toString() ) ;
			}
		}
		return srtFilesAndData ;
	}

	/**
	 * Read the input file into memory using the srt parser.
	 * @param inputFile The srt file.
	 * @return The text of the whole file, or null if a problem occurs.
	 */
	public String readSRTFile( final File inputFile )
	{
		assert( inputFile != null ) ;
		
		final String srtFileData = getFirstMinutesOfSRTFile( inputFile, -1 ) ;

		return srtFileData ;
	}
	
	/**
	 * Read each of the input files into memory using the srt parser.
	 * @param inputFiles The srt files.
	 * @return A list of Pairs of the form (srtFile, srtData). The data is null for a file that could not be read.
	 */
	public List< Pair< File, String > > readSRTFiles( final List< File > inputFiles )
	{
		assert( inputFiles != null ) ;

		List< Pair< File, String > > srtFilesAndData = new ArrayList< Pair< File, String > >( );
		for( File inputFile : inputFiles )
		{
			try
			{
				Pair< File, String > pairInfo = Pair.of( inputFile, getFirstMinutesOfSRTFile( inputFile, -1 ) ) ;
				srtFilesAndData.add( pairInfo ) ;
			}
			catch( Exception theException )
			{
				log.warning( "Error reading file " + inputFile.getAbsolutePath() + ": " + theException.toString() ) ;
			}
		}
		return srtFilesAndData ;
	}

	/**
	 * Strip the input data of common subtitle markings, letter case and extra spaces to make comparisons between srt
	 *  files of different origins more accurate.
	 * @param inputSRTData The text to normalize.
	 * @return The normalized text.
	 */
	public String normalizeSRTData( final String inputSRTData )
	{
		assert( inputSRTData != null ) ;
		
		// NOTE: replace() takes plain text, not a regex, so text in [brackets] is not actually removed here.
		String normalizedSRTData = inputSRTData.replace( "<i>", "" ).replace( "</i>", "" ).replace( "\\[.*\\]", "" ).toLowerCase() ;
		normalizedSRTData = StringUtils.normalizeSpace( normalizedSRTData ) ;
		return normalizedSRTData ;
	}

	/**
	 * Parse a timecode string of the format: 00:00:03,437 and return the time in milliseconds.
	 * @param timecode The timecode; hours:minutes:seconds,milliseconds.
	 * @return The time in milliseconds.
	 */
	protected long parseTimecode( final String timecode )
	{
		assert( timecode != null ) ;

		final String[] parts = timecode.split( ":" ) ;
		final int hours = Integer.parseInt( parts[ 0 ] ) ;
		final int minutes = Integer.parseInt( parts[ 1 ] ) ;
		final String[] secondsAndMillis = parts[ 2 ].split( "," ) ;
		final int seconds = Integer.parseInt( secondsAndMillis[ 0 ] ) ;
		final int milliseconds = Integer.parseInt( secondsAndMillis[ 1 ] ) ;

		return (long) hours * 3600 * 1000 + 
				(long) minutes * 60 * 1000 + 
				(long) seconds * 1000 + 
				milliseconds ;
	}
	
	/**
	 * Write an empty marker for a video, named "name.en.srt" and placed beside it.
	 * @param probeResult Describes the video.
	 */
	public void writeEmptySRTFile( final FFmpeg_ProbeResult probeResult )
	{
		assert( probeResult != null ) ;
		
		final File inputFile = new File( probeResult.getFileNameWithPath() ) ;
		final String srtFileName = FilenameUtils.getBaseName( probeResult.getFileNameWithoutPath() ) + ".en.srt" ;
		final File srtOutputFile = new File( inputFile.getParentFile(), srtFileName ) ;
	
		writeEmptySRTFile( srtOutputFile ) ;
	}

	/**
	 * Write a marker srt file whose only subtitle is the word "Empty", shown for one second. It is a valid srt file, and
	 *  its presence tells the workflow that there is nothing left to do for that subtitle.
	 * This overwrites outputFile if it exists, and does so even in test mode.
	 * @param outputFile The srt file to write.
	 */
	public void writeEmptySRTFile( final File outputFile )
	{
		assert( outputFile != null ) ;

		try
		{
			List< String > emptySRTFileData = new ArrayList< String >() ;
			emptySRTFileData.add( "1" ) ;
			emptySRTFileData.add( "00:00:01,000 --> 00:00:02,000" ) ;
			emptySRTFileData.add( "Empty" ) ;
			
			Files.write( outputFile.toPath(), emptySRTFileData ) ;
		}
		catch( Exception theException )
		{
			log.warning( "Exception writing empty srt file (" + outputFile.getAbsolutePath() + "): " + theException.toString() ) ;
		}
	}
	
	/**
	 * Same as the File form of this method.
	 * @param outputFileNameWithPath Full path of the srt file to write.
	 */
	public void writeEmptySRTFile( final String outputFileNameWithPath )
	{
		assert( outputFileNameWithPath != null ) ;
		assert( !outputFileNameWithPath.isBlank() ) ;
		
		final File outputFile = new File( outputFileNameWithPath ) ;
		writeEmptySRTFile( outputFile ) ;
	}
}
