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
		if( !outputFile.exists() )
		{
			log.warning( getName() + " Output file does not exist: " + outputFile.getAbsolutePath() ) ;
			commandSuccess = false ;
		}

		if( outputFile.length() < 10 )
		{
			// Output file is too small
			// Build a small srt file so we won't try to create another SRT file in the future.
			log.info( getName() + " Output file too small: " + outputFile.getAbsolutePath() + "; creating empty srt file" ) ;

			SRTFileUtils srtFileUtils = new SRTFileUtils( log, common ) ;
			srtFileUtils.writeEmptySRTFile( outputFile ) ;

			commandSuccess = true ;
		}

		if( !commandSuccess )
		{
			log.warning( getName() + " OCR failed for input file: " + fileToOCR.getAbsolutePath() ) ;
		}

		if( fileToOCR.getAbsolutePath().endsWith( ".sup" ) )
		{
			// Only delete the output file if it was a sup file
			fileToOCR.delete() ;
		}

		setWorkInProgress( false ) ;
		return commandSuccess ;
	}

	@Override
	public String getUpdateString()
	{
		return "Database size: " + createSRTWithOCRCollection.countDocuments() ;
	}
}
