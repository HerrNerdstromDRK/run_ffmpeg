package run_ffmpeg;

import java.io.File;
import java.util.logging.Logger;

import com.google.common.collect.ImmutableList;
import com.mongodb.client.MongoCollection;

/**
 * This class processes OCR requests from the database.
 */
public class WorkflowStageThread_SubtitleOCR extends WorkflowStageThread
{
	/// The createSRTWithOCRCollection is the collection of file names with paths to OCR.
	protected transient MongoCollection< JobRecord_FileNameWithPath > createSRTWithOCRCollection = null ;

	public WorkflowStageThread_SubtitleOCR( final String threadName, Logger log, Common common, MoviesAndShowsMongoDB masMDB )
	{
		super( threadName, log, common, masMDB ) ;

		initObject() ;
	}

	private void initObject()
	{
		createSRTWithOCRCollection = masMDB.getAction_CreateSRTsWithOCRCollection() ;
	}

	/**
	 * Override this method. This method performs the work intended for subclass instances of this class.
	 * @return true if work completed false if no work completed.
	 */
	public boolean doAction()
	{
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
		ocrExecuteCommand.add( common.getPathToSeconv() ) ;
		ocrExecuteCommand.add( fileToOCR.getAbsolutePath() ) ;
		ocrExecuteCommand.add( "subrip" ) ;
		ocrExecuteCommand.add( "--ocr-engine:llamacpp" ) ;
		ocrExecuteCommand.add( "--ocr-url:http://127.0.0.1:8080" ) ;
		ocrExecuteCommand.add( "--ocr-language:English" ) ;
		ocrExecuteCommand.add( "--fix-common-errors" ) ;
		ocrExecuteCommand.add( "--remove-formatting" ) ;
		ocrExecuteCommand.add( "--remove-line-breaks" ) ;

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

	@Override
	public String getUpdateString()
	{
		return "Database size: " + createSRTWithOCRCollection.countDocuments() ;
	}
}
