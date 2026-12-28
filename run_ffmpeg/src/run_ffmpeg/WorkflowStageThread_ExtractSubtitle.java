package run_ffmpeg;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;
import java.util.regex.Pattern;

import org.apache.commons.io.FilenameUtils;
import org.bson.conversions.Bson;

import com.google.common.collect.ImmutableList;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;

import run_ffmpeg.ffmpeg.FFmpeg_ProbeResult;
import run_ffmpeg.ffmpeg.FFmpeg_Stream;

/**
 * Extract stage: copies the English subtitle streams out of a video file into separate files beside it.
 *
 * <p>Supported workflow: subtitles (first stage).</p>
 * <pre>
 * Input queue:  action_extractsubtitle (video files, filled by Subtitles_LoadDatabase)
 * Output queue: action_createsrtswithocr (.sup files only) or
 *               action_createsrtswithtranscribe (the video itself, if it has no usable subtitles)
 * </pre>
 *
 * <p>What happens to a video depends on its streams:</p>
 * <ul>
 * <li>PGS or HDMV text subtitles: written as .sup and queued for OCR.</li>
 * <li>SubRip or mov_text subtitles: written directly as .srt; already text, so the job is complete.</li>
 * <li>No extractable English subtitles (including DVD/VobSub subtitles): the video is queued for transcription.</li>
 * <li>No audio: an "Empty" .srt marker is written so the file is not considered again.</li>
 * <li>Already has subtitle files: skipped.</li>
 * </ul>
 *
 * <p>Output names, where N is the stream index in the video: the first stream becomes "Movie (2009).en.sup" (or .srt),
 *  and each later one "Movie (2009).en.N.sup".</p>
 *
 * <p>The video itself is only ever read. It must never be added to the OCR queue, because the OCR stage deletes its
 *  input file when it finishes. The transcribe queue is the one for videos; that stage never deletes its input.</p>
 */
public class WorkflowStageThread_ExtractSubtitle extends WorkflowStageThread
{
	/// Pull jobs from the extractSubtitleCollection
	protected transient MongoCollection< JobRecord_FileNameWithPath > extractSubtitleCollection = null ;

	/// Push transcribe jobs here for videos that have audio but no subtitles that can be extracted.
	protected transient MongoCollection< JobRecord_FileNameWithPath > createSRTWithTranscribeCollection = null ;

	/// Push OCR jobs here for .sup files that are created as a result of extracting PGS subtitles.
	protected transient MongoCollection< JobRecord_FileNameWithPath > createSRTWithOCRCollection = null ;

	/// All FFmpeg_ProbeResults known when this thread was created, keyed by absolute path.
	/// Saves running ffprobe for files that ProbeDirectories has already examined. Each extract thread has its own copy,
	///  and it is never refreshed.
	protected Map< String, FFmpeg_ProbeResult > allProbeInfoInstances = null ;

	/// Only take jobs whose path matches this prefix, normally one extract thread per drive.
	/// "" means the object will service all drive prefixes. Used as part of a regular expression, see doAction().
	protected String drivePrefix = "" ;
	
	/// The codec_type that ffprobe reports for a subtitle stream. The names below are ffprobe codec_name values.
	static final String codecTypeSubTitleNameString = "subtitle" ;
	/// Blu-ray subtitles, stored as images. Extracted as .sup and needs OCR.
	static final String codecNameSubTitlePGSString = "hdmv_pgs_subtitle" ; // pgs image format; subtitle edit does a decent job of OCR
	/// Blu-ray text subtitles. Extracted as .sup and sent through OCR like PGS.
	static final String codecNameSubtitleHDMVString = "hdmv_text_subtitle" ; // outputs as .sup and can process like pgs
	/// SubRip text subtitles. Extracted directly as .srt.
	static final String codecNameSubTitleSRTString = "subrip" ; // srt files
	/// DVD (VobSub) subtitles, stored as images. Not in extractableSubTitleCodecNames, so these are never extracted.
	static final String codecNameSubTitleDVDSubString = "dvd_subtitle" ; // vob sub image format; need to use other means (AI?); subtitle edit does a poor job of OCR
	/// Text subtitles used in .mp4 files. Converted to .srt.
	static final String codecNameSubtitleMovText = "mov_text" ; // also shows as Timed Text in mp4 files.

	/// The language tags accepted for subtitles. A stream with no language tag is also accepted.
	static final String[] allowableSubTitleLanguages =
		{
				"eng",
				"en"
		} ;

	/// The subtitle codec names to be extracted. A codec added here also needs a case in
	///  buildFFmpegSubTitleExtractionOptionsString() to choose its output format.
	static final String[] extractableSubTitleCodecNames =
		{
				codecNameSubTitlePGSString,
				codecNameSubTitleSRTString,
				codecNameSubtitleMovText, // Roku can show this natively -- no need to extract.
				codecNameSubtitleHDMVString
		} ;

	/**
	 * Create the stage and load all known probe results, which can take a while for a large library.
	 * @param threadName Name to use in log messages.
	 * @param log Logger to share.
	 * @param common Shared helper object.
	 * @param masMDB Shared database connection.
	 */
	public WorkflowStageThread_ExtractSubtitle( final String threadName, Logger log, Common common, MoviesAndShowsMongoDB masMDB )
	{
		super( threadName, log, common, masMDB ) ;

		initObject() ;
	}

	/**
	 * Connect to the job queues and load the probe results into memory.
	 */
	private void initObject()
	{
		// Pull jobs from the extractSubtitleCollection
		extractSubtitleCollection = masMDB.getAction_ExtractSubtitleCollection() ;
		log.info( "Extract subtitle database has " + extractSubtitleCollection.countDocuments() + " object(s) currently loaded." ) ;

		// Push videos without usable subtitles into the transcribe collection
		createSRTWithTranscribeCollection = masMDB.getAction_CreateSRTsWithTranscribeCollection() ;
		log.fine( "AI database has " + createSRTWithTranscribeCollection.countDocuments() + " object(s) currently loaded." ) ;

		createSRTWithOCRCollection = masMDB.getAction_CreateSRTsWithOCRCollection() ;
		log.fine( "OCR database has " + createSRTWithOCRCollection.countDocuments() + " object(s) currently loaded." ) ;

		allProbeInfoInstances = new HashMap< String, FFmpeg_ProbeResult >() ;

		log.info( "Loading all FFmpeg_ProbeResults..." ) ;
		final List< FFmpeg_ProbeResult > allProbeInfoInstancesList = masMDB.getAllProbeInfoInstances() ;
		log.info( "Loaded " + allProbeInfoInstancesList.size() + " FFmpeg_ProbeResult(s)." ) ;

		log.info( "Sorting probe results..." ) ;
		for( FFmpeg_ProbeResult theProbeResult : allProbeInfoInstancesList )
		{
			allProbeInfoInstances.put( theProbeResult.getFileNameWithPath(), theProbeResult ) ;
		}
		log.info( "Done." ) ;
	}

	/**
	 * Take one job for this thread's drive from the extract queue and process it.
	 * @return true if a job was taken, whatever its outcome; false if there was nothing for this thread to do.
	 */
	public boolean doAction()
	{
		if( 0 == extractSubtitleCollection.countDocuments() )
		{
			// Empty -- nothing to extract
			return false ;
		}
		
		// Find the next job with the matching prefix.
		// The prefix is not escaped, so the backslash in "C:\" escapes the "." that follows it. It still selects the right
		// jobs because MongoDB matches the expression anywhere in the path.
		final Pattern prefixPattern = Pattern.compile( getDrivePrefix() + ".*" ) ;
		final Bson prefixBsonFilter = Filters.regex( "fileNameWithPath", prefixPattern ) ;
		// Find and remove in one atomic step, so no other thread or computer can take the same job.
		final JobRecord_FileNameWithPath fileNameWithPathToExtract = extractSubtitleCollection.findOneAndDelete( prefixBsonFilter ) ;
			
		if( null == fileNameWithPathToExtract )
		{
			// No drive prefix jobs available for this thread.
			// This is to be expected if the collection has no jobs for this thread.
			// Keep running in case a job appears.
			return false ;
		}
		setWorkInProgress( true ) ;
		
		final File inputFile = new File( fileNameWithPathToExtract.getFileNameWithPath() ) ;
		extractSubtitlesFromFile( inputFile ) ;

		setWorkInProgress( false ) ;

		return true ;
	}

	/**
	 * Build the part of the ffmpeg command that selects each subtitle stream and names its output file.
	 * The rest of the command ("ffmpeg -i ...") is built by extractSubtitlesFromFile().
	 * @param probeResult Describes the video and its streams.
	 * @param supFiles Output parameter: each .sup file that ffmpeg will create is added to this list.
	 * @return The ffmpeg options; empty if the file has no subtitle stream that can be extracted.
	 */
	public ImmutableList.Builder< String > buildFFmpegSubTitleExtractionOptionsString( FFmpeg_ProbeResult probeResult, final List< File > supFiles )
	{
		assert( probeResult != null ) ;
		assert( supFiles != null ) ;

		final File inputFile = new File( probeResult.getFileNameWithPath() ) ;

		// The ffmpegOptionsCommandString will contain only the options to extract subtitles
		// from the given FFmpegProbeResult
		// All of the actual ffmpeg command build ("ffmpeg -i ...") happens elsewhere
		ImmutableList.Builder< String > ffmpegOptionsCommandString = new ImmutableList.Builder< String >() ;

		// includedSubTitleStreams will include only allowable subtitle streams to extract
		final List< FFmpeg_Stream > extractableSubTitleStreams = findExtractableSubTitleStreams( probeResult ) ;

		// If the file has multiple subtitle streams that can be extracted, then ensure we name the
		// first such stream without a stream index #
		boolean processedFirstStream = false ;

		for( FFmpeg_Stream stStream : extractableSubTitleStreams )
		{
			// TEST: Looking for a way to determine if the file has a valid subtitle stream
			// Trying by checking if this subtitle stream has a tag named "NUMBER_OF_BYTES-eng" and its value is at least 250
			// -- lowest I've seen for a valid subtitle stream is 30025
			// NUMBER_OF_BYTES-eng is only present in some files. Without it, the stream is extracted and any .sup file that turns
			// out to be too small is removed afterwards by PruneSmallSUPFiles.
			Map< String, String > tags = stStream.tags ;
			if( !tags.isEmpty() )
			{
				final String numberOfBytesEngString = tags.get( "NUMBER_OF_BYTES-eng" ) ;
				if( numberOfBytesEngString != null )
				{
					//					log.info( "numberOfBytesEngString: " + numberOfBytesEngString ) ;
					Integer numberOfBytesEngInteger = Integer.valueOf( numberOfBytesEngString ) ;
					if( numberOfBytesEngInteger.intValue() < 250 )
					{
						// Invalid stream?
						log.info( "Skipping subtitle stream because its number of bytes is too small: " + numberOfBytesEngString + " < 250" ) ;
						continue ;
					}
				}
			}

			//			if( stStream.duration < 1.0 )
			//			{
			//				// No valid subtitle stream
			//				log.info( "Skipping subtitle stream due to short duration: " + stStream.duration ) ;
			//				continue ;
			//			}
			final int streamIndex = stStream.index ;

			// -map 0:$streamNumber -c:s copy "$supFileName"

			// Select the stream by its index within the whole file: -map 0:$streamIndex -c:s copy "$outputFileName"
			ffmpegOptionsCommandString.add( "-map", "0:" + streamIndex ) ;

			// Create the output filename
			// First, replace the .mkv with empty string: Movie (2000).mkv -> Movie (2009)
			//				String outputFileName = theFile.getMKVFileNameWithPath().replace( ".mkv", "" ) ;
			final String outputPath = FilenameUtils.getFullPath( inputFile.getAbsolutePath() ) ;
			String outputFileNameWithPath = common.addPathSeparatorIfNecessary( outputPath )
					+ FilenameUtils.getBaseName( inputFile.getAbsolutePath() ) ;

			// Movie (2009) -> Movie (2009).en.1.sup or Movie (2009).en.1.srt
			outputFileNameWithPath += ".en" ;
			if( extractableSubTitleStreams.size() > 1 )
			{
				// More than one stream -- include a stream id to the second and beyond streams
				if( !processedFirstStream )
				{
					// This is the first stream -- do NOT add a stream #
					processedFirstStream = true ;
				}
				else
				{
					// This is not the first subtitle stream in a file with multiple subtitle streams.
					// Add a stream index # to the filename
					outputFileNameWithPath += "." + streamIndex ;
				}
			}

			// Choose the output format. Only the .sup results are recorded, because only images need OCR.
			if( stStream.codec_name.equals( codecNameSubTitlePGSString ) || stStream.codec_name.equals( codecNameSubtitleHDMVString ))
			{
				outputFileNameWithPath += ".sup" ;
				supFiles.add( new File( outputFileNameWithPath ) ) ;
				ffmpegOptionsCommandString.add( "-c:s", "copy", outputFileNameWithPath ) ;
			}
			// Already SubRip text: copy it unchanged.
			else if( stStream.codec_name.equals( codecNameSubTitleSRTString ) )
			{
				outputFileNameWithPath += ".srt" ;
				ffmpegOptionsCommandString.add( "-c:s", "copy", outputFileNameWithPath ) ;
			}
			// Text in an mp4-specific format: ffmpeg converts it to SubRip.
			else if( stStream.codec_name.equals( codecNameSubtitleMovText ) )
			{
				outputFileNameWithPath += ".srt" ;
				ffmpegOptionsCommandString.add( "-c:s", "srt", outputFileNameWithPath ) ;
			}
		}
		log.fine( "ffmpegOptionsCommandString: "
				+ common.toStringForCommandExecution( ffmpegOptionsCommandString.build() ) ) ;
		return ffmpegOptionsCommandString ;	
	}

	/**
	 * Extract the subtitles from one video and queue any resulting .sup files for OCR.
	 * Failures are logged and the job is not requeued.
	 * @param inputFile The video file. Never modified, moved or deleted.
	 */
	protected void extractSubtitlesFromFile( final File inputFile )
	{
		if( (null == inputFile) || !inputFile.exists() )
		{
			return ;
		}

		// The loader already checked this, but the same file may be queued twice or have been handled since then.
		if( Subtitles_LoadDatabase.subtitlesAlreadyExtracted( log, inputFile ) )
		{
			// Has srt/sup files already -- nothing to extract.
			return ;
		}

		// getProbeResult() pulls from the database or, if not there, runs ffprobe explicitly.
		final FFmpeg_ProbeResult inputProbeResult = getProbeResult( inputFile ) ;
		if( null == inputProbeResult )
		{
			log.warning( "Failed to probe file: " + inputFile.getAbsolutePath() ) ;
			return ;
		}
		
		if( !inputProbeResult.hasAudio() )
		{
			// No audio stream in this file.
			log.info( "No audio stream for file " + inputProbeResult.getFileNameWithPath() + "; creating empty srt file" ) ;
			
			SRTFileUtils srtFileUtils = new SRTFileUtils( log, common ) ;
			srtFileUtils.writeEmptySRTFile( inputProbeResult ) ;
			return ;
		}

		// Build a set of options for an ffmpeg command based on the JSON input
		// If no suitable subtitles are found, the options string will be empty
		// supFileNames will hold the names of the sup files ffmpeg will generate
		List< File > supFiles = new ArrayList< File >() ;
		ImmutableList.Builder< String > subTitleExtractionOptionsString =
				buildFFmpegSubTitleExtractionOptionsString( inputProbeResult, supFiles ) ;
		
		// If subTitleExtractionOptionsString is empty, then no usable subtitle streams were found
		if( subTitleExtractionOptionsString.build().isEmpty() )
		{
			// No usable streams found, so there is nothing to extract and nothing to OCR. Create the subtitles from the audio.
			// Never add the video file itself to the OCR queue: that queue is for extracted .sup files only.
			log.info( "No extractable subtitle streams, queueing for transcription: " + inputFile.getAbsolutePath() ) ;
			addToDatabase_Transcribe( inputFile ) ;
			return ;
		}
		// PC: subtitle options string is non-empty and the inputFile has at least one valid subtitle stream that
		// can be extracted.

		// Build the ffmpeg command
		ImmutableList.Builder< String > ffmpegSubTitleExtractCommand = new ImmutableList.Builder<String>() ;
		ffmpegSubTitleExtractCommand.add( common.getPathToFFmpeg() ) ;
		// -y overwrites existing output without asking. The outputs are only the .en*.sup/.en*.srt files named above.
		ffmpegSubTitleExtractCommand.add( "-y" ) ;
		// Read further into the file than ffmpeg's default, because the first subtitle may appear long after the start.
		ffmpegSubTitleExtractCommand.add( "-analyzeduration", Common.getAnalyzeDurationString() ) ;
		ffmpegSubTitleExtractCommand.add( "-probesize", Common.getProbeSizeString() ) ;
		ffmpegSubTitleExtractCommand.add( "-i", inputFile.getAbsolutePath() ) ;
		ffmpegSubTitleExtractCommand.addAll( subTitleExtractionOptionsString.build() ) ;

		boolean executeSuccess = common.executeCommand( ffmpegSubTitleExtractCommand ) ;
		if( !executeSuccess )
		{
			log.warning( "Failed to extract PGS: " + inputFile.getAbsolutePath() ) ;
		}
		else
		{
			// Successful extract.
			// Prune the current folder for small sup files.
			PruneSmallSUPFiles pssf = new PruneSmallSUPFiles() ;
			//			final File regularFile = new File( inputFile.getAbsolutePath() ) ;
			// This checks every .sup file in the folder and its subfolders, not only the ones just created.
			pssf.pruneFolder( inputFile.getParent() ) ;

			// Now pass any remaining sup files to the pipeline for OCR.
			List< File > remainingSupFiles = new ArrayList< File >() ;
			for( File checkFile : supFiles )
			{
				if( checkFile.exists() )
				{
					remainingSupFiles.add( checkFile ) ;
				}
				else
				{
					// .sup file was purged indicating it was too small
					inputProbeResult.setSmallSubtitleStreams( true ) ;
				}
			}

			addToDatabase_OCR( remainingSupFiles ) ;
		}
	}

	/**
	 * Queue one file for OCR.
	 * @param fileToOCR Must be a .sup file; the OCR stage refuses anything else.
	 */
	public void addToDatabase_OCR( final File fileToOCR )
	{
		assert( fileToOCR != null ) ;

		createSRTWithOCRCollection.insertOne( new JobRecord_FileNameWithPath( fileToOCR ) ) ;
	}

	/**
	 * Queue several files for OCR. Does nothing if the list is empty, because insertMany() rejects an empty list.
	 * @param filesToOCR Must all be .sup files; the OCR stage refuses anything else.
	 */
	public void addToDatabase_OCR( final List< File > filesToOCR )
	{
		assert( filesToOCR != null ) ;

		// Build a JobRecord for each and then add all at once.
		List< JobRecord_FileNameWithPath > jobRecords = new ArrayList< JobRecord_FileNameWithPath >() ;
		filesToOCR.forEach( file -> jobRecords.add( new JobRecord_FileNameWithPath( file ) ) ) ;

		if( !jobRecords.isEmpty() )
		{
			createSRTWithOCRCollection.insertMany( jobRecords ) ;
		}
	}

	/**
	 * Queue one video for transcription.
	 * @param fileToTranscribe The video file; the transcribe stage refuses anything else.
	 */
	public void addToDatabase_Transcribe( final File fileToTranscribe )
	{
		assert( fileToTranscribe != null ) ;

		createSRTWithTranscribeCollection.insertOne( new JobRecord_FileNameWithPath( fileToTranscribe ) ) ;
	}

	/**
	 * Find the subtitle streams that can be extracted: a supported codec, and in English or with no language tag.
	 * @param probeResult Describes the video and its streams.
	 * @return A non-null list, although it may be empty.
	 */
	public List< FFmpeg_Stream > findExtractableSubTitleStreams( FFmpeg_ProbeResult probeResult )
	{
		List< FFmpeg_Stream > extractableSubTitleStreams = new ArrayList< FFmpeg_Stream >() ;

		for( FFmpeg_Stream theStream : probeResult.streams )
		{
			log.fine( "Checking stream: " + theStream ) ;
			if( !theStream.codec_type.equals( codecTypeSubTitleNameString ) )
			{
				// Not a subtitle stream
				log.fine( "Ignoring stream: " + theStream ) ;
				continue ;
			}
			// Post condition: theStream is a subtitle stream

			// Check for a language tag
			if( theStream.tags.containsKey( "language" ) )
			{
				boolean isAllowableLanguage = isAllowableSubTitleLanguage( theStream.tags.get( "language" ) ) ;
				if( !isAllowableLanguage )
				{
					// Has a language tag, but it is not allowable
					log.fine( "Found subtitle with language tag but NOT allowable: "
							+ theStream.tags.get( "language" ) ) ;
					continue ;
				}
			}
			// Post condition: this is a subtitle stream with an allowable language

			if( isExtractableSubTitleCodecName( theStream.codec_name ) )
			{
				// Found allowable subtitle type
				log.fine( "Found allowable subtitle stream: " + theStream ) ;
				extractableSubTitleStreams.add( theStream ) ;
			}
		} // for( stream )
		return extractableSubTitleStreams ;
	}

	
	
	/**
	 * @return The drive prefix whose jobs this thread processes.
	 */
	public String getDrivePrefix()
	{
		return drivePrefix ;
	}

	/**
	 * Return the stream information for a file, from memory if known or else by running ffprobe.
	 * A new probe result is not saved to the database.
	 * @param inputFile The video file.
	 * @return The probe result, or null if ffprobe fails.
	 */
	public FFmpeg_ProbeResult getProbeResult( final File inputFile )
	{
		assert( inputFile != null ) ;

		FFmpeg_ProbeResult theProbeResult = allProbeInfoInstances.get( inputFile.getAbsolutePath() ) ;
		if( null == theProbeResult )
		{
			theProbeResult = common.ffprobeFile( inputFile, log ) ;
		}
		return theProbeResult ;
	}

	/**
	 * @return The number of extract jobs waiting, for all drives.
	 */
	@Override
	public String getUpdateString()
	{
		return "Database size: " + extractSubtitleCollection.countDocuments() ;
	}

	/**
	 * Check for .srt files belonging to a video, such as "name.en.srt" or "name.en.3.srt".
	 * Not currently called by this stage, which uses Subtitles_LoadDatabase.subtitlesAlreadyExtracted() instead.
	 * @param inputFile The video file.
	 * @return true if at least one matching .srt file exists.
	 */
	public boolean hasMatchingSRTFiles( final File inputFile )
	{
		assert( inputFile != null ) ;

		// First, check for the presence of .srt file(s).
		final File parentDir = inputFile.getParentFile() ;
		final String baseNameQuoted = Pattern.quote( FilenameUtils.getBaseName( inputFile.getName() ) ) ;
		final String srtPatternString = baseNameQuoted + "\\.en(?:\\.(\\d)+)?\\.srt" ;
		final Pattern srtPattern = Pattern.compile( srtPatternString ) ;
		final List< File > srtFiles = common.getFilesInDirectoryByRegex( parentDir, srtPattern ) ;

		if( !srtFiles.isEmpty() )
		{
			log.fine( "Found matching srt file(s) for file " + inputFile.getAbsolutePath() + "; skipping." ) ;
			return true ;
		}

		return false ;
	}

	/**
	 * @param audioLanguage The language tag of a subtitle stream (despite the parameter name).
	 * @return true if the language is one of allowableSubTitleLanguages, ignoring case.
	 */
	public static boolean isAllowableSubTitleLanguage( final String audioLanguage )
	{
		for( String allowableLanguage : allowableSubTitleLanguages )
		{
			if( allowableLanguage.equalsIgnoreCase( audioLanguage ) )
			{
				// Found an allowable language
				return true ;
			}
		}
		// No allowable language found
		return false ;
	}

	/**
	 * @param stCodeName The ffprobe codec_name of a subtitle stream.
	 * @return true if the codec is one of extractableSubTitleCodecNames, ignoring case.
	 */
	public static boolean isExtractableSubTitleCodecName( final String stCodeName )
	{
		for( String allowableCodecName : extractableSubTitleCodecNames )
		{
			if( allowableCodecName.equalsIgnoreCase( stCodeName ) )
			{
				// Found an allowable code name
				return true ;
			}
		}
		// No allowable code name found
		return false ;
	}

	/**
	 * @param drivePrefix The drive prefix whose jobs this thread should process, such as "C:\", or ".*" for all.
	 */
	public void setDrivePrefix( String drivePrefix )
	{
		this.drivePrefix = drivePrefix ;
	}
}
