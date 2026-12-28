package run_ffmpeg;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;

import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.StringUtils;

import com.mongodb.client.MongoCollection;

/**
 * Entry point that runs the background workflows. It starts one or more worker threads for each stage, monitors
 *  them, and shuts everything down when the work is finished or a stop file appears.
 *
 * <p>Supported workflows:</p>
 * <pre>
 * 1. Subtitles (image subtitles inside a video become .srt files that Plex can use):
 *      Subtitles_LoadDatabase              finds videos and fills the queues (run separately, beforehand)
 *        -> action_extractsubtitle         queue of video files
 *      WorkflowStageThread_ExtractSubtitle video -> .en*.sup (images) and/or .en*.srt (text)
 *        -> action_createsrtswithocr       queue of .sup files only
 *      WorkflowStageThread_SubtitleOCR     .sup -> .srt, then deletes the .sup
 *        (uses the llama-server process owned by WorkflowStageThread_RunLlamaCPPServer)
 *
 * 2. Movie choice (adds the {tmdb-...} tag to movie folder and file names):
 *      UpdateNamesWithTMDB                 looks movies up in The Movie Database (run separately)
 *        -> action_makemoviechoice         ambiguous matches; the movie_choice web app asks the user to pick
 *        -> action_mademoviechoice         queue of decided movies
 *      WorkflowStageThread_MadeMovieChoice renames the files and the folder
 *
 * 3. Transcription (creates subtitles from the audio of videos that have no usable subtitles):
 *      WorkflowStageThread_ExtractSubtitle finds such videos
 *        -> action_createsrtswithtranscribe queue of video files
 *      WorkflowStageThread_SubtitleTranscribe video -> .srt, using whisper.cpp. Never deletes the video.
 * </pre>
 *
 * <p>The work is done in two phases, because llama-server and whisper.cpp both need most of the graphics card's memory:</p>
 * <ol>
 * <li>Everything except transcription, until all of those threads are idle. They are then stopped, llama-server included.</li>
 * <li>Transcription, if there are videos in its queue and whisper.cpp is installed on this computer.</li>
 * </ol>
 *
 * <p>Rules shared by all stages:</p>
 * <ul>
 * <li>Jobs live in MongoDB collections that act as queues. Each stage is responsible for queueing the work of the
 *  stage that follows it; the orchestrator never moves jobs itself.</li>
 * <li>A job is removed from its queue BEFORE it is processed. The removal is atomic, so several threads, or several
 *  instances of this program on different computers, can share a queue without doing the same job twice.</li>
 * <li>A failed job is deliberately NOT put back. Automatically retrying a job that always fails would loop forever.
 *  Failures are logged; run the loader again to requeue the work.</li>
 * </ul>
 * @author Dan
 */
public class WorkflowOrchestrator
{
	/// Logger shared with every stage thread.
	protected transient Logger log = null ;
	/// Shared helper object: tool paths, file searches, running external commands and the test mode flag.
	protected transient Common common = null ;
	/// The single database connection shared by all stage threads.
	protected transient MoviesAndShowsMongoDB masMDB = null ;

	/// File name to which to log activities for this application.
	private final String logFileName = "log_workflow_orchestrator.txt" ;
	/// Create a file with this name to request a clean shutdown. Each thread finishes its current job first.
	private final transient String stopFileName = "C:\\Temp\\stop_workflow.txt" ;

	/// Every stage thread of the current phase, in the order in which they are started and stopped.
	private transient List< WorkflowStageThread > threadList = new ArrayList< WorkflowStageThread >() ;

	/// The time, in ms, between status updates to the console.
	protected final long infoFrequency = 10000 ;
	/// The time, in ms, of the last status update. Zero makes the first update happen immediately.
	protected long lastInfoUpdate = 0 ;

	/// The time, in ms, at which at least one thread was last seen working.
	/// Initialized to the current time by the constructor, so the idle timeout starts counting at launch.
	protected long timeLastWorkAccomplished = 0 ;

	/// The max amount of time to wait for a single thread to become active.
	/// If all threads are idle for this amount of time (or higher), then the
	/// application will shutdown.
	protected final long maxIdleThreadTimeout = 30000 ;
	/// Number of OCR threads. Each one runs its own seconv process, and all of them share one llama-server.
	protected int numOCRThreads = 4 ;
	/// Number of transcribe threads. Each one loads its own copy of the speech model (about 4 GB of graphics memory), so
	///  more than one is rarely useful. Zero turns transcription off; its jobs then stay in the queue.
	protected int numTranscribeThreads = 1 ;
	/// When true, only the extract stage (and llama-server) is started; .sup files simply accumulate in the OCR queue.
	protected boolean doExtractOnly = false ;

	/**
	 * Create the logger, the shared helpers and the database connection. No threads are created until execute().
	 */
	public WorkflowOrchestrator()
	{
		log = Common.setupLogger( logFileName, this.getClass().getName() ) ;
		common = new Common( log ) ;

		// Establish connection to the database.
		masMDB = new MoviesAndShowsMongoDB( log ) ;

		setTimeLastWorkAccomplished( System.currentTimeMillis() ) ;
	}

	/**
	 * Program entry point. Takes no arguments; settings are changed in execute() and in the fields above.
	 * @param args Unused.
	 */
	public static void main( final String[] args )
	{
		WorkflowOrchestrator wfo = new WorkflowOrchestrator() ;
		wfo.execute() ;
	}

	/**
	 * Run the workflows from start to finish: first every stage except transcription, then transcription if it is needed.
	 */
	public void execute()
	{
		// Test mode is process-wide: when it is true, no external command runs and no file is renamed.
		common.setTestMode( false ) ;
		setDoExtractOnly( false ) ;

		// This also starts llama-server and waits until it is ready, so it can take a while.
		setupThreads() ;
	
		// Only start threads if execution is permitted
		// NOTE: llama-server is already running at this point, and this early return does not stop it.
		if( common.shouldStopExecution( getStopFileName() ) )
		{
			log.info( "Stopping execution due to presence of stop file." ) ;
			return ;
		}
		runThreads() ;

		// Phase two. All of the threads above have ended and llama-server is stopped, so the graphics card is free.
		if( shouldTranscribe() )
		{
			setupTranscribeThreads() ;
			runThreads() ;
		}
		log.info( "Program shut down complete." ) ;
	}

	/**
	 * Run one phase: start every thread in threadList, then watch until either the stop file appears or every thread has
	 *  been idle for maxIdleThreadTimeout. Finally, stop and join every thread.
	 */
	private void runThreads()
	{
		// Restart the idle countdown for this phase.
		setTimeLastWorkAccomplished( System.currentTimeMillis() ) ;

		//		log.info( "Starting threads..." ) ;
		for( WorkflowStageThread theThread : threadList )
		{
			log.info( "Starting thread " + theThread.toString() + "..." ) ;
			theThread.start() ;
		}
		log.info( "Started " + threadList.size() + " thread(s)" ) ;
	
		// Main monitoring loop. The stage threads do the work; this thread only reports status and watches for shutdown.
		while( !common.shouldStopExecution( getStopFileName() ) && !idleThreadsTimeout() )
		{
			try
			{
				// Anything for this thread to do?
				if( timeToUpdateStatus() )
				{
					logUpdate() ;
					setLastInfoUpdate( System.currentTimeMillis() ) ;
				}
	
				updateIdleThreadTimer() ;				
				Thread.sleep( 100 ) ;
			}
			catch( Exception e )
			{
				log.warning( "Exception: " + e.toString() ) ;
			}
		}
	
		if( common.shouldStopExecution( getStopFileName() ) )
		{
			log.info( "Shutting down due to presence of stop file: " + getStopFileName() ) ;
		}
		else if( idleThreadsTimeout() )
		{
			log.info( "Shutting down due to idle thread timeout of " + (getMaxIdleThreadTimeout() / 1000) + " seconds" ) ;
		}
		else
		{
			log.warning( "Shutting down for UNKNOWN reason" ) ;
		}
	
		// Shutdown the threads.
		log.info( "Stopping threads..." ) ;
		for( WorkflowStageThread theThread : threadList )
		{
			log.info( "Stopping thread: " + theThread.getName() ) ;
			// Only a request: the thread leaves its loop after completing its current job.
			theThread.stopRunning() ;
		}
		log.info( "Stopped " + threadList.size() + " thread(s)" ) ;
	
		log.info( "Joining threads..." ) ;
		for( WorkflowStageThread theThread : threadList )
		{
			try
			{
				// Wait for the current job to finish, which may take several minutes for an extract, an OCR or a transcription.
				theThread.join() ;
			}
			catch( Exception e )
			{
				log.warning( "Exception stopping thread " + theThread.toString() + ": " + e.toString() ) ;
			}
			log.info( "Joined thread: " + theThread.toString() ) ;
		}
		log.info( "Joined " + threadList.size() + " thread(s)" ) ;
	}

	/**
	 * Report whether no thread is currently processing a job.
	 * @return true if every thread is idle; false if at least one is working.
	 */
	protected boolean areAllThreadsIdle()
	{
		for( WorkflowStageThread theThread : threadList )
		{
			if( theThread.isWorkInProgress() )
			{
				// This thread is NOT idle.
				return false ;
			}
		}
		return true ;
	}

	/**
	 * @return The time, in ms, between status updates.
	 */
	public long getInfoFrequency()
	{
		return infoFrequency ;
	}

	/**
	 * @return The time, in ms, of the last status update.
	 */
	public long getLastInfoUpdate()
	{
		return lastInfoUpdate ;
	}

	/**
	 * @return How long, in ms, all threads must be idle before the program shuts down.
	 */
	public long getMaxIdleThreadTimeout()
	{
		return maxIdleThreadTimeout ;
	}

	/**
	 * @return The number of OCR threads to create.
	 */
	public int getNumOCRThreads()
	{
		return numOCRThreads ;
	}

	/**
	 * @return The number of transcribe threads to create.
	 */
	public int getNumTranscribeThreads()
	{
		return numTranscribeThreads ;
	}

	/**
	 * @return The full path of the file whose presence requests a shutdown.
	 */
	public String getStopFileName()
	{
		return stopFileName ;
	}

	/**
	 * @return The time, in ms, at which a thread was last seen working.
	 */
	public long getTimeLastWorkAccomplished()
	{
		return timeLastWorkAccomplished ;
	}

	/**
	 * Decide whether the program has run out of work.
	 * @return true if all threads have been idle for at least the timeout; false otherwise.
	 */
	protected boolean idleThreadsTimeout()
	{
		final long currentTime = System.currentTimeMillis() ;
		final long durationOfIdleThreads = currentTime - getTimeLastWorkAccomplished() ;

		return (durationOfIdleThreads >= getMaxIdleThreadTimeout()) ;
	}

	/**
	 * @return true if only the extract stage should run.
	 */
	public boolean isDoExtractOnly()
	{
		return doExtractOnly ;
	}

	/**
	 * Log one status line per thread: its name, whether it is working, and how many jobs remain in its queue.
	 */
	protected void logUpdate()
	{
		try
		{
			for( WorkflowStageThread theThread : threadList )
			{
				String threadInfo = StringUtils.rightPad( theThread.getName(), 7 ) ;
				//				threadInfo += (theThread.getState() == Thread.State.TIMED_WAITING) ? "(SLEEP)" : "ACTIVE" ;
				threadInfo += ": workInProgress: " + theThread.isWorkInProgress() ;

				// getUpdateString() queries the database, so an outage surfaces here as an exception and is only logged.
				final String threadUpdateString = theThread.getUpdateString() ;
				if( !threadUpdateString.isBlank() ) threadInfo += ": " + theThread.getUpdateString() ;

				log.info( threadInfo ) ;
			}
		}
		catch( Exception theException )
		{
			log.warning( "Exception: " + theException.toString() ) ;
		}
	}

	/**
	 * Must be called before setupThreads() to have any effect.
	 * @param doExtractOnly true to run only the extract stage.
	 */
	public void setDoExtractOnly( final boolean doExtractOnly )
	{
		this.doExtractOnly = doExtractOnly ;
	}

	/**
	 * @param lastInfoUpdate The time, in ms, of the last status update.
	 */
	public void setLastInfoUpdate( final long lastInfoUpdate )
	{
		this.lastInfoUpdate = lastInfoUpdate ;
	}

	/**
	 * Must be called before setupThreads() to have any effect.
	 * @param numOCRThreads The number of OCR threads to create.
	 */
	public void setNumOCRThreads( final int numOCRThreads )
	{
		this.numOCRThreads = numOCRThreads ;
	}

	/**
	 * Must be called before setupThreads() to have any effect.
	 * @param numTranscribeThreads The number of transcribe threads to create.
	 */
	public void setNumTranscribeThreads( final int numTranscribeThreads )
	{
		this.numTranscribeThreads = numTranscribeThreads ;
	}

	/**
	 * @param timeLastWorkAccomplished The time, in ms, at which a thread was last seen working.
	 */
	public void setTimeLastWorkAccomplished( final long timeLastWorkAccomplished )
	{
		this.timeLastWorkAccomplished = timeLastWorkAccomplished ;
	}

	/**
	 * Create one extract thread per drive or network share that has a job waiting.
	 * Extraction mostly reads large files, so one thread per drive keeps every drive busy without making several
	 *  threads compete for the same disk.
	 * The set of drives is decided once, at startup. If the queue has jobs at startup, then jobs added later for some
	 *  other drive wait until the next run. If the queue is empty, a single thread serves every drive.
	 */
	private void setupExtractThreads()
	{
		// Setup one thread for each drive.
		/// Drive prefixes that already have a thread, such as "C:\" or "\\server\".
		Set< String > drivePrefixes = new HashSet< String >() ;

		// Iterate through all of the extract jobs in the database and create a new extract thread for each.
		MongoCollection< JobRecord_FileNameWithPath > extractSubtitleCollection = masMDB.getAction_ExtractSubtitleCollection() ;
		for( JobRecord_FileNameWithPath extractJob : extractSubtitleCollection.find() )
		{
			final String jobPrefix = FilenameUtils.getPrefix( extractJob.getFileNameWithPath() ) ;
			if( drivePrefixes.contains( jobPrefix ) )
			{
				// Already present in the drive prefixes. Skip it.
				continue ;
			}
			// PC: First-seen for this drive prefix
			WorkflowStageThread_ExtractSubtitle extractThread = new WorkflowStageThread_ExtractSubtitle(
					"Extract - " + jobPrefix, log, common, masMDB ) ;
			extractThread.setName( "Extract - " + jobPrefix ) ;
			extractThread.setDrivePrefix( jobPrefix ) ;
			threadList.add( extractThread ) ;

			drivePrefixes.add( jobPrefix ) ;
		}
		
		if( drivePrefixes.isEmpty() )
		{
			// No extract jobs currently available.
			// Make sure a basic extract job is available to handle new extract jobs.
			WorkflowStageThread_ExtractSubtitle extractThread = new WorkflowStageThread_ExtractSubtitle(
					"Extract - .*", log, common, masMDB ) ;
			extractThread.setName( "Extract - .*" ) ;
			extractThread.setDrivePrefix( ".*" ) ;
			threadList.add( extractThread ) ;
		}
	}

	/**
	 * Create every stage thread of the first phase, without starting them. Does nothing if the threads already exist.
	 */
	private void setupThreads()
	{
		if( !threadList.isEmpty() )
		{
			// Threads already setup
			return ;
		}
		
		//		WorkflowStageThread_ProbeFile probeFileThread = new WorkflowStageThread_ProbeFile(
		//				"probeFileThread", log, common, masMDB ) ;
		//		threadList.add( probeFileThread ) ;
		//		WorkflowStageThread_TranscodeMKVFiles transcodeMKVFilesThread = new WorkflowStageThread_TranscodeMKVFiles(
		//				"transcodeMKVFilesThread", log, common, masMDB ) ;
		//		threadList.add( transcodeMKVFilesThread ) ;

//		log.info( "Setting up llama server" ) ;
		// Create this one first: its constructor blocks until llama-server is ready, so no OCR thread can run too early.
		WorkflowStageThread_RunLlamaCPPServer llamaCPPServerThread = new WorkflowStageThread_RunLlamaCPPServer( logFileName, log, common, masMDB ) ;
		llamaCPPServerThread.setName( "llamaCppServerThread" ) ;
		threadList.add( llamaCPPServerThread ) ;
//		log.info( "llama server running..." ) ;
		
		setupExtractThreads() ;

		// The remaining stages are skipped for an extract-only run.
		if( !isDoExtractOnly() )
		{
			WorkflowStageThread_MadeMovieChoice madeMovieChoiceThread = new WorkflowStageThread_MadeMovieChoice(
					"MadeMovieChoice", log, common, masMDB ) ;
			madeMovieChoiceThread.setName( "MadeMovieChoice" ) ;
			threadList.add( madeMovieChoiceThread ) ;

			for( int threadNum = 0 ; threadNum < getNumOCRThreads() ; ++ threadNum )
			{
				final String threadName = "OCR_" + threadNum ;
				WorkflowStageThread_SubtitleOCR ocrThread = new WorkflowStageThread_SubtitleOCR( threadName, log, common, masMDB ) ;
				ocrThread.setName( threadName ) ;
				threadList.add( ocrThread ) ;
			}
		}
	}

	/**
	 * Replace the threads of the first phase, which must have ended, with the transcribe threads.
	 */
	private void setupTranscribeThreads()
	{
		threadList.clear() ;
		for( int threadNum = 1 ; threadNum <= getNumTranscribeThreads() ; ++ threadNum )
		{
			final String threadName = "AI_" + threadNum ;
			WorkflowStageThread_SubtitleTranscribe transcribeThread = new WorkflowStageThread_SubtitleTranscribe(
					threadName, log, common, masMDB ) ;
			transcribeThread.setName( threadName ) ;
			threadList.add( transcribeThread ) ;
		}
	}

	/**
	 * Decide whether to run the transcription phase.
	 * whisper.cpp is checked before any job is taken, so on a computer without it the jobs stay queued for another one.
	 * @return true if transcription is turned on and possible, there is work for it, and no shutdown was requested.
	 */
	private boolean shouldTranscribe()
	{
		if( isDoExtractOnly() || (getNumTranscribeThreads() <= 0) || common.shouldStopExecution( getStopFileName() ) )
		{
			return false ;
		}

		final long numJobs = masMDB.getAction_CreateSRTsWithTranscribeCollection().countDocuments() ;
		log.info( "Number of files to transcribe: " + numJobs ) ;
		return (numJobs > 0) && (new WhisperCPP( log, common )).isInstalled() ;
	}

	/**
	 * @return true if at least infoFrequency ms have passed since the last status update.
	 */
	protected boolean timeToUpdateStatus()
	{
		final long currentTime = System.currentTimeMillis() ;
		final long timeSinceLastUpdate = currentTime - getLastInfoUpdate() ;
		if( timeSinceLastUpdate >= getInfoFrequency() )
		{
			return true ;
		}
		return false ;
	}

	/**
	 * Restart the idle countdown if any thread is working right now. When all threads are idle the saved time is left
	 *  alone, so the idle duration keeps growing until idleThreadsTimeout() returns true.
	 */
	protected void updateIdleThreadTimer()
	{
		if( !areAllThreadsIdle() )
		{
			// Work happening right now
			setTimeLastWorkAccomplished( System.currentTimeMillis() ) ;
		}
	}
}
