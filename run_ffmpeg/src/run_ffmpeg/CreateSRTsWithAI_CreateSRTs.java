package run_ffmpeg;

import java.util.logging.Logger;

/**
 * Runs only the transcribe stage: works through the transcribe queue, then exits. Use this to transcribe without running
 *  the rest of the workflow. Close any other program that needs the graphics card, such as llama-server, first.
 *
 * <p>Supported workflow: transcription. The work itself is done by WorkflowStageThread_SubtitleTranscribe, called
 *  directly rather than as a thread.</p>
 */
public class CreateSRTsWithAI_CreateSRTs
{
	/// Setup the logging subsystem
	private Logger log = null ;

	/// The set of methods and variables for common use.
	private Common common = null ;

	private MoviesAndShowsMongoDB masMDB = null ;
	
	/// File name to which to log activities for this application.
	private static final String logFileName = "log_create_srts_with_ai_create_srts.txt" ;
	private static final String stopFileName = "C:\\Temp\\stop_create_srts_with_ai.txt" ;
	
	public CreateSRTsWithAI_CreateSRTs()
	{
		log = Common.setupLogger( logFileName, this.getClass().getName() ) ;
		common = new Common( log ) ;
		masMDB = new MoviesAndShowsMongoDB( log ) ;
	}
	
	public static void main( String[] args )
	{
		(new CreateSRTsWithAI_CreateSRTs()).execute() ;
	}
	
	/**
	 * Transcribe every video in the queue. Stops early, after the current video, if the stop file appears.
	 */
	public void execute()
	{
		// Check before taking any job, because a job is removed from the queue as soon as it is taken.
		if( !(new WhisperCPP( log, common )).isInstalled() )
		{
			return ;
		}

		final WorkflowStageThread_SubtitleTranscribe transcribeStage = new WorkflowStageThread_SubtitleTranscribe(
				"Transcribe", log, common, masMDB ) ;
		transcribeStage.setName( "Transcribe" ) ;
		while( shouldKeepRunning() && transcribeStage.doAction() )
		{
			// doAction() does the work, and returns false once the queue is empty.
		}
		log.info( "Done." ) ;
	}
	
	public String getStopFileName()
	{
		return stopFileName ;
	}
	
	public boolean shouldKeepRunning()
	{
		return !common.shouldStopExecution( getStopFileName() ) ;
	}
}
