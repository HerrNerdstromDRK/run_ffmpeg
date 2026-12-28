package run_ffmpeg;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.logging.Logger;
import java.util.regex.Pattern;

import org.apache.commons.io.FilenameUtils;

import com.mongodb.client.MongoCollection;

/**
 * Fills the job queues for the subtitle workflow. Run this first, then run WorkflowOrchestrator to do the work.
 *
 * <p>Supported workflow: subtitles (the loader that comes before the first stage).</p>
 * <pre>
 * For each video in the chosen folders, depending on the files already beside it:
 *   name.*.sup exists  -> queue the .sup files in action_createsrtswithocr (a previous run did not finish)
 *   name.*.srt exists  -> nothing to do
 *   none of these      -> queue the video in action_extractsubtitle
 * </pre>
 *
 * <p>Videos to transcribe are not queued here. The extract stage does that, once it finds that a video has no usable
 *  subtitles.</p>
 *
 * <p>NOTE: existing jobs are not checked, so running this twice before the queues are empty queues everything twice.
 *  The stages tolerate duplicates, but the queue sizes will look wrong.</p>
 */
public class Subtitles_LoadDatabase
{
	/// Setup the logging subsystem
	protected Logger log = null ;
	/// Shared helper object, used here for file searches.
	protected Common common = null ;

	/// Database connection that provides the job queues.
	protected transient MoviesAndShowsMongoDB masMDB = null ;
	/// Queue of video files whose subtitles need to be extracted.
	protected transient MongoCollection< JobRecord_FileNameWithPath > extractSubtitleCollection = null ;
	/// Queue of .sup files that need OCR.
	protected transient MongoCollection< JobRecord_FileNameWithPath > createSRTWithOCRCollection = null ;
	/// Queue of videos that need transcription. Only used here to report its size; the extract stage fills it.
	protected transient MongoCollection< JobRecord_FileNameWithPath > createSRTWithTranscribeCollection = null ;

	/// File name to which to log activities for this application.
	private static final String logFileName = "log_subtitles_loaddatabase.txt" ;

	/// If the file by the given name is present, stop this processing at the
	/// next iteration of the main loop.
	//	private static final String stopFileName = "C:\\Temp\\stop_subtitles_loaddatabase.txt" ;

	/**
	 * Create a standalone loader with its own logger and helpers. Used by main().
	 */
	public Subtitles_LoadDatabase()
	{
		log = Common.setupLogger( logFileName, this.getClass().getName() ) ;
		common = new Common( log ) ;

		initObject() ;
	}

	/**
	 * Create a loader that shares the caller's logger and helpers.
	 * @param log Logger to share.
	 * @param common Shared helper object.
	 */
	public Subtitles_LoadDatabase( Logger log, Common common )
	{
		this.log = log ;
		this.common = common ;

		initObject() ;
	}

	/**
	 * Connect to the database and log how many jobs each queue already has.
	 */
	private void initObject()
	{
		masMDB = new MoviesAndShowsMongoDB( log ) ;

		extractSubtitleCollection = masMDB.getAction_ExtractSubtitleCollection() ;
		log.info( "Extract subtitle database has " + extractSubtitleCollection.countDocuments() + " object(s) currently loaded." ) ;

		createSRTWithOCRCollection = masMDB.getAction_CreateSRTsWithOCRCollection() ;
		log.info( "OCR database has " + createSRTWithOCRCollection.countDocuments() + " object(s) currently loaded." ) ;

		createSRTWithTranscribeCollection = masMDB.getAction_CreateSRTsWithTranscribeCollection() ;
		log.info( "AI database has " + createSRTWithTranscribeCollection.countDocuments() + " object(s) currently loaded" ) ;		
	}

	/**
	 * Program entry point. Takes no arguments; choose the folders to load in execute().
	 * @param args Unused.
	 */
	public static void main( final String[] args )
	{
		(new Subtitles_LoadDatabase()).execute() ;
	}

	/**
	 * Search the chosen folders, including subfolders, and queue the next step for every video found.
	 */
	public void execute()
	{
		// Build the list of folders to extract and process
		// Edit this list to choose what to load.
		List< String > foldersToExtractAndConvert = new ArrayList< String >() ;
		//foldersToExtractAndConvert.add( Common.getAllMediaFolders() ) ;
		foldersToExtractAndConvert.add( "C:\\Media\\To_OCR" ) ;
//		foldersToExtractAndConvert.add( "E:\\To_OCR" ) ;
//		foldersToExtractAndConvert.add( Common.getPathToTVShows() ) ;
//		foldersToExtractAndConvert.add( Common.getPathToMovies() ) ;
//		foldersToExtractAndConvert.add( Common.getPathToOCR() ) ;
		//		foldersToExtractAndConvert.add( Common.getPathToStaging() ) ;
		//		foldersToExtractAndConvert.add( "C:\\Temp" ) ;
		//		foldersToExtractAndConvert.add( "\\\\skywalker\\Media\\TV_Shows\\A Pup Named Scooby-Doo (1988) {tvdb-73546}" ) ;

		log.info( "Loading files from which to extract subtitles in " + foldersToExtractAndConvert.toString() ) ;

		// Find and load video files (mkv/mp4/etc.) into the database to extract.
		log.info( "Searching for video files to extract..." ) ;

		final List< File > videoFiles = common.getFilesInDirectoryByExtension( foldersToExtractAndConvert, Common.getVideoExtensions() ) ;
		log.info( "Found " + videoFiles.size() + " video file(s) with extension " + Arrays.toString( Common.getVideoExtensions() ) ) ;
		
		// Check each video file for the presence of .srt and .sup files.
		for( File videoFile : videoFiles )
		{
			// Check for .sup files individually -- it's possible that a previous workflow has ocr'd only
			// one or several, but not all, of the .sup files for any given videoFile.
			// Check for matching sup files to OCR.
			final List< File > matchingSupFiles = getMatchingFiles( videoFile, "sup" ) ;
			if( !matchingSupFiles.isEmpty() )
			{
				addToDatabase_OCR( matchingSupFiles ) ;
				// Has a matching .sup file, so it has already been extracted.
				continue ;
			}
			
			// Check for matching .srt files
			final List< File > matchingSRTFiles = getMatchingFiles( videoFile, "srt" ) ;
			if( !matchingSRTFiles.isEmpty() )
			{
				// No need to extract.
				continue ;
			}

			// PC: no .srt or .sup: Need to extract
			addToDatabase_Extract( videoFile ) ;
		} // for( videoFile )

		log.info( "Number of files to extract: " + extractSubtitleCollection.countDocuments() ) ;
		log.info( "Number of files to OCR: " + createSRTWithOCRCollection.countDocuments() ) ;
		log.info( "Number of files to transcribe: " + createSRTWithTranscribeCollection.countDocuments() ) ;

		log.info( "Shutdown." ) ;
	}
	
	/**
	 * Find the files that belong to a video: same folder, same name, different extension.
	 * For example, if videoFile is "Maleficent Mistress Of Evil (2019) {tmdb-420809}.mkv", and extensionToMatch is "sup",
	 *  return all files that match "Maleficent Mistress Of Evil (2019) {tmdb-420809}.*sup" (regex).
	 * @param videoFile The video file.
	 * @param extensionToMatch The extension to look for, without a leading dot.
	 *  At least one more part, such as ".en", must come between the name and the extension, as in "name.en.srt".
	 * @return A non-null list, although it may be empty.
	 */
	public List< File > getMatchingFiles( final File videoFile, final String extensionToMatch )
	{
		final String videoFileExtension = FilenameUtils.getExtension( videoFile.getAbsolutePath() ) ;
		final String videoFileNameWithoutExtensionOrDot = videoFile.getName().replace( "." + videoFileExtension, "" ) ;
		// Movie names contain characters such as ( ) { } that have a special meaning in a regex, so quote the name.
		final String quotedVideoFileNameWithoutExtensionOrDot = Pattern.quote( videoFileNameWithoutExtensionOrDot ) ;
		
		final String matchPatternString = quotedVideoFileNameWithoutExtensionOrDot + "\\..*\\." + extensionToMatch + "$" ;
		final Pattern matchPattern = Pattern.compile( matchPatternString ) ;
		
		List< File > matchingFiles = common.getFilesInDirectoryByRegex( videoFile.getParentFile(), matchPattern ) ;
		return matchingFiles ;
	}
	
	/**
	 * Evaluate a file to see if already has its subtitles extracted. Specifically, return true if any of the following
	 *  files are present for the given inputFile:
	 *  - fileName.en.srt
	 *  - fileName.en.sup
	 * Called by the extract stage immediately before extracting.
	 *
	 * NOTE: only names ending in ".mkv" are handled. For any other extension, replace() changes nothing, the "subtitle
	 *  file" is then the video itself, and this returns true. As a result, .mp4 files are never extracted.
	 * @param log Logger. Currently only checked for null.
	 * @param inputFile The video file.
	 * @return true if any of those files exist; false otherwise.
	 */
	public static boolean subtitlesAlreadyExtracted( Logger log, final File inputFile )
	{
		assert( log != null ) ;
		assert( inputFile != null ) ;
		//		assert( inputFile.getAbsolutePath().endsWith( ".mkv" ) ) ;

		final String srtFileName = inputFile.getName().replace( ".mkv", ".en.srt" ) ;
		final File srtFile = new File( inputFile.getParentFile(), srtFileName ) ;
		if( srtFile.exists() )
		{
			return true ;
		}

		final String supFileName = inputFile.getName().replace( ".mkv", ".en.sup" ) ;
		final File supFile = new File( inputFile.getParentFile(), supFileName ) ;
		if( supFile.exists() )
		{
			return true ;
		}

		return false ;		
	}

	/**
	 * Queue one video for subtitle extraction.
	 * @param inputFile The video file.
	 */
	public void addToDatabase_Extract( final File inputFile )
	{
		assert( inputFile != null ) ;

		extractSubtitleCollection.insertOne( new JobRecord_FileNameWithPath( inputFile.getAbsolutePath() ) ) ;
	}

	/**
	 * Queue several videos for subtitle extraction. Does nothing if the list is empty.
	 * @param inputFiles The video files.
	 */
	public void addToDatabase_Extract( final List< File > inputFiles )
	{
		assert( inputFiles != null ) ;

		// Build a JobRecord for each and then add all at once.
		List< JobRecord_FileNameWithPath > jobRecords = new ArrayList< JobRecord_FileNameWithPath >() ;
		inputFiles.forEach( file -> jobRecords.add( new JobRecord_FileNameWithPath( file ) ) ) ;

		if( !jobRecords.isEmpty() )
		{
			extractSubtitleCollection.insertMany( jobRecords ) ;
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
	 * Queue several files for OCR. Does nothing if the list is empty.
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
}
