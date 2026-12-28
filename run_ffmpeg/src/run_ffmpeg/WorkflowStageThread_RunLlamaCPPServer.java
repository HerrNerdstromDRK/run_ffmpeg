package run_ffmpeg;

import java.io.BufferedReader;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import com.google.common.collect.ImmutableList;

/**
 * Owns the llama-server process that performs the text recognition for the OCR stage.
 *
 * <p>Supported workflow: subtitles (a support service, with no job queue of its own). WorkflowStageThread_SubtitleOCR
 *  depends on it.</p>
 *
 * <p>Unlike the other stages, the important work happens in the constructor: it starts the server and waits until it
 *  is ready. After that, the thread only reads and discards the server's output. That matters, because a process whose
 *  output is never read eventually blocks when the pipe fills up.</p>
 *
 * <p>If the server cannot be started, a warning is logged and the program continues; each OCR then fails and keeps its
 *  .sup file.</p>
 */
public class WorkflowStageThread_RunLlamaCPPServer extends WorkflowStageThread
{
	
	/// The running llama-server, or null if it could not be started.
	protected Process theProcess = null ;
	/// Reads the combined normal and error output of llama-server.
	protected BufferedReader inputStreamReader = null ;
	
	/**
	 * Start llama-server. Does not return until the server is ready or has failed to start.
	 * @param threadName Name to use in log messages.
	 * @param log Logger to share.
	 * @param common Shared helper object.
	 * @param masMDB Shared database connection. Not used by this stage.
	 */
	public WorkflowStageThread_RunLlamaCPPServer( final String threadName, Logger log, Common common, MoviesAndShowsMongoDB masMDB )
	{
		super( threadName, log, common, masMDB ) ;
		startLlamaCPPServer() ;
	}
	
	/**
	 * Launch llama-server and read its output until it reports that it is accepting requests.
	 */
	protected void startLlamaCPPServer()
	{
		ImmutableList.Builder< String > llamaCPPServerExecuteCommand = new ImmutableList.Builder<String>() ;
		llamaCPPServerExecuteCommand.add( common.getPathToLlamaCPPServer() ) ;
		// The OCR model, by its Hugging Face name. llama-server downloads it on first use.
		llamaCPPServerExecuteCommand.add( "-hf", "ggml-org/GLM-OCR-GGUF:F16" ) ;
		// Number of requests handled at once, shared by all of the OCR threads.
		llamaCPPServerExecuteCommand.add( "--parallel", "12" ) ;
		
		try
		{
			// This runs in the constructor, so it lowers the priority of the thread creating this object, not of this thread.
			Thread.currentThread().setPriority( Thread.MIN_PRIORITY ) ;
			final ProcessBuilder theProcessBuilder = new ProcessBuilder( llamaCPPServerExecuteCommand.build().toArray( new String[ 1 ] ) ) ;
			theProcessBuilder.redirectErrorStream( true ) ;
			
			theProcess = theProcessBuilder.start() ;
			inputStreamReader = theProcess.inputReader() ;
			
			String inputStreamLine = null ;
			String lastInputStreamLine = "" ; // never null
			
			// Keep reading until I find the "listening on" message indicating that the server is running
			// The loop also ends, without a warning, if the process exits before it is ready (readLine() returns null).
			while( (inputStreamLine = inputStreamReader.readLine()) != null )
			{
				if( inputStreamLine.equalsIgnoreCase( lastInputStreamLine ) )
				{
					// Same as last input
					continue ;
				}
				lastInputStreamLine = inputStreamLine ;
				
				log.fine( inputStreamLine ) ;

				if( inputStreamLine.contains( "listening on" ) )
				{
					// Server is now running
					log.info( "llamaCPPServer running" ) ;
					break ;
				}
				
			} // while( readLine() )
		}
		catch( Exception theException )
		{
			log.warning( "Exception: " + theException + " for command: " + llamaCPPServerExecuteCommand ) ;
		}
	}

	/**
	 * Discard whatever output llama-server has produced since the last call. Server output counts as work in progress, so
	 *  an active server also holds off the orchestrator's idle timeout.
	 * @return true if any output was read; false if there was none or an error occurred.
	 */
	public boolean doAction()
	{
		try
		{
			if( !inputStreamReader.ready() )
			{
				setWorkInProgress( false ) ;
				return false ;
			}
			
			// Read as many lines as are ready
			while( inputStreamReader.ready() )
			{
				inputStreamReader.readLine() ;
				setWorkInProgress( true ) ;
			}
		}
		catch( Exception theException )
		{
			log.warning( "Exception: " + theException.toString() ) ;
			return false ;
		}
		
		return true ;
	}

	/**
	 * @return Always blank; this stage has no queue to report on.
	 */
	@Override
	public String getUpdateString()
	{
		return "" ;
	}
	
	/**
	 * Stop llama-server, then this thread. The orchestrator calls this before the OCR threads have necessarily finished,
	 *  so an OCR in progress at shutdown may fail. Its .sup file is kept.
	 */
	public void stopRunning()
	{
		try
		{
			theProcess.destroy() ;
			// Wait until it is really gone, because the transcribe stage needs the graphics memory that it was using.
			theProcess.waitFor( 10, TimeUnit.SECONDS ) ;
		}
		catch( Exception theException )
		{
			log.warning( "Exception: " + theException.toString() ) ;
			theException.printStackTrace() ;
		}
		super.stopRunning() ;
	}
}
