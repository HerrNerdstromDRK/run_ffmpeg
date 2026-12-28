package run_ffmpeg;

import java.io.File;
import java.util.logging.Logger;

import com.google.common.collect.ImmutableList;
import com.mongodb.client.MongoCollection;

/**
 * OCR stage: turns one image subtitle file (.sup) into a text subtitle file (.srt) beside it.
 *
 * <p>Supported workflow: subtitles (second and last stage).</p>
 * <pre>
 * Input queue:  action_createsrtswithocr (.sup files, filled by WorkflowStageThread_ExtractSubtitle, and by
 *               Subtitles_LoadDatabase for .sup files left over from an earlier run)
 * Output queue: none
 * </pre>
 *
 * <p>The text recognition is done by seconv (the command line version of Subtitle Edit), which sends the images to the
 *  llama-server started by WorkflowStageThread_RunLlamaCPPServer. Several of these threads run at the same time.</p>
 *
 * <p>This stage DELETES its input file once the matching .srt exists, which is why it refuses any file that is not a
 *  .sup. Without that check, a video in the queue could be deleted. If the OCR fails, the .sup is kept and the job is
 *  not requeued; running Subtitles_LoadDatabase again will queue it.</p>
 */
public class WorkflowStageThread_SubtitleOCR extends WorkflowStageThread
{
	/// The queue of .sup files waiting for OCR.
	protected transient MongoCollection< JobRecord_FileNameWithPath > createSRTWithOCRCollection = null ;

	/**
	 * @param threadName Name to use in log messages.
	 * @param log Logger to share.
	 * @param common Shared helper object.
	 * @param masMDB Shared database connection.
	 */
	public WorkflowStageThread_SubtitleOCR( final String threadName, Logger log, Common common, MoviesAndShowsMongoDB masMDB )
	{
		super( threadName, log, common, masMDB ) ;

		initObject() ;
	}

	/**
	 * Connect to the OCR job queue.
	 */
	private void initObject()
	{
		createSRTWithOCRCollection = masMDB.getAction_CreateSRTsWithOCRCollection() ;
	}

	/**
	 * Take one .sup file from the queue, OCR it to .srt, and delete the .sup if that succeeded.
	 * @return true if the file now has an .srt; false if the queue was empty, or the job was refused or failed.
	 */
	public boolean doAction()
	{
		// Find and remove in one atomic step, so no other thread or computer can take the same job.
		final JobRecord_FileNameWithPath ocrJobRecord = createSRTWithOCRCollection.findOneAndDelete( null ) ;
		if( null == ocrJobRecord )
		{
			// No more entries left to process.
			return false ;
		}
		setWorkInProgress( true ) ;

		final String fileNameWithPathToOCR = ocrJobRecord.getFileNameWithPath() ;
		final File fileToOCR = new File( fileNameWithPathToOCR ) ;
		if( !fileNameWithPathToOCR.toLowerCase().endsWith( ".sup" ) )
		{
			// This stage deletes its input file when done, so it must only ever handle extracted .sup files.
			// Drop anything else (such as a video file) without touching it.
			log.warning( getName() + " Ignoring OCR job that is not a .sup file: " + fileToOCR.getAbsolutePath() ) ;
			setWorkInProgress( false ) ;
			return false ;
		}
		if( !fileToOCR.exists() )
		{
			log.warning( "fileToOCR does not exist: " + fileToOCR.getAbsolutePath() ) ;
			setWorkInProgress( false ) ;
			return false ;
		}

		// Check if the output file already exists.
		// "Movie (2009).en.3.sup" becomes "Movie (2009).en.3.srt", which is also the name that seconv chooses.
		final String outputFileName = Common.replaceExtension( fileToOCR.getAbsolutePath(), ".srt" ) ;
		File outputFile = new File( outputFileName ) ;
		if( outputFile.exists() )
		{
			log.warning( "OCR output file already exists: " + outputFileName ) ;
			
			// Since the srt file already exists, no need to keep the .sup files.
			fileToOCR.delete() ;
			setWorkInProgress( false ) ;
			return true ;
		}

		log.info( getName() + " Running OCR on file: " + fileToOCR.getAbsolutePath() ) ;

		ImmutableList.Builder< String > ocrExecuteCommand = new ImmutableList.Builder<String>() ;
		// seconv <input> <output format> <options>. The address is where llama-server listens by default.
		ocrExecuteCommand.add( common.getPathToSeconv() ) ;
		ocrExecuteCommand.add( fileToOCR.getAbsolutePath() ) ;
		ocrExecuteCommand.add( "subrip" ) ;
		ocrExecuteCommand.add( "--ocr-engine:llamacpp" ) ;
		ocrExecuteCommand.add( "--ocr-url:http://127.0.0.1:8080" ) ;
		ocrExecuteCommand.add( "--ocr-language:English" ) ;
		ocrExecuteCommand.add( "--fix-common-errors" ) ;
		ocrExecuteCommand.add( "--remove-formatting" ) ;
		ocrExecuteCommand.add( "--remove-line-breaks" ) ;

		// false: do not copy seconv's output to the log.
		boolean commandSuccess = common.executeCommand( ocrExecuteCommand, false ) ;
		log.info( getName() + " OCR on file " + fileToOCR.getAbsolutePath() + ": " + commandSuccess ) ;

		// Reset the output file and check if it now exists as a result of conducting an OCR.
		outputFile = new File( outputFileName ) ;
		if( !commandSuccess )
		{
			// seconv failed (for example, llama-server was not reachable). Keep the .sup file so the OCR
			// can be retried; the job itself is not re-queued, by design.
			log.warning( getName() + " OCR failed for input file: " + fileToOCR.getAbsolutePath() + "; keeping input file" ) ;
			setWorkInProgress( false ) ;
			return false ;
		}
		if( !outputFile.exists() )
		{
			// seconv reported success but wrote nothing. Treat as a failure and keep the input file.
			log.warning( getName() + " Output file does not exist: " + outputFile.getAbsolutePath() + "; keeping input file" ) ;
			setWorkInProgress( false ) ;
			return false ;
		}

		// Even the smallest real .srt entry (number, times and text) is longer than 10 bytes.
		if( outputFile.length() < 10 )
		{
			// seconv succeeded but the output is essentially empty (no recognizable text).
			// Write a small marker srt file so we won't try to OCR this file again in the future.
			log.info( getName() + " Output file too small: " + outputFile.getAbsolutePath() + "; creating empty srt file" ) ;

			SRTFileUtils srtFileUtils = new SRTFileUtils( log, common ) ;
			srtFileUtils.writeEmptySRTFile( outputFile ) ;
		}

		// OCR succeeded: the .sup file is no longer needed.
		// The check at the top of this method guarantees that fileToOCR is a .sup file.
		fileToOCR.delete() ;

		setWorkInProgress( false ) ;
		return commandSuccess ;
	}

	/**
	 * @return The number of .sup files waiting for OCR.
	 */
	@Override
	public String getUpdateString()
	{
		return "Database size: " + createSRTWithOCRCollection.countDocuments() ;
	}
}
