package run_ffmpeg;

import java.util.logging.Logger;

/**
 * Base class for every stage run by the WorkflowOrchestrator. It supplies the polling loop, a clean way to stop, and
 *  the status that the orchestrator monitors.
 *
 * <p>Supported workflows: all of them (subtitles, movie choice and transcription). This class does no work itself;
 *  each subclass handles one stage by overriding doAction().</p>
 *
 * <p>What a subclass must do in doAction():</p>
 * <ul>
 * <li>Take at most one job from its queue, process it, and queue any work for the next stage.</li>
 * <li>Return true to be called again immediately, or false to pause briefly first.</li>
 * <li>Call setWorkInProgress( true ) once it has a job and setWorkInProgress( false ) on every way out.
 *  A flag left at true makes the orchestrator believe the thread is busy, so the idle timeout never happens.</li>
 * </ul>
 */
public class WorkflowStageThread extends Thread
{
	/// Name used by toString() and the shutdown log. Separate from Thread.getName(), which the orchestrator sets itself.
	private String threadName = null ;
	/// Logger shared with the orchestrator.
	protected transient Logger log = null ;
	/// Shared helper object owned by the orchestrator.
	protected transient Common common = null ;
	/// Shared database connection owned by the orchestrator.
	protected transient MoviesAndShowsMongoDB masMDB = null ;
	/// The loop in run() continues while this is true. Cleared by stopRunning(), which another thread calls.
	private boolean keepRunning = true ;
	
	/// true if work is currently in progress, false otherwise.
	/// Important for subclasses to maintain this variable, as it tells the orchestrator whether the thread should be
	///  counted as part of the idle timeout checks.
	protected boolean workInProgress = false ;

	/**
	 * @param threadName Name to use in log messages.
	 * @param log Logger to share.
	 * @param common Shared helper object.
	 * @param masMDB Shared database connection.
	 */
	public WorkflowStageThread( final String threadName, Logger log, Common common, MoviesAndShowsMongoDB masMDB )
	{
		this.threadName = threadName ;
		this.log = log ;
		this.common = common ;
		this.masMDB = masMDB ;
	}

	/**
	 * The polling loop: call doAction() repeatedly until asked to stop.
	 */
	@Override
	public void run()
	{
		while( doKeepRunning() )
		{
			try
			{
				if( !doAction() )
				{
					// If no work was completed, then sleep. Otherwise, proceed immediately to the next action.
					Thread.sleep( 500 ) ;
				}
			}
			// Keep the thread alive: one bad job must not end the stage. The failed job is already out of its queue.
			// NOTE: if doAction() threw while workInProgress was true, the flag stays true until a later job clears it.
			catch( Exception e )
			{
				log.warning( getThreadName() + " Exception: " + e.toString() ) ;
			}
		}
		log.info( getThreadName() + " shut down." ) ;
	}

	/**
	 * Perform one unit of work. Every subclass must override this; the base version only logs a warning.
	 * @return true if work was completed (call again immediately), false if not (pause before the next call).
	 */
	public boolean doAction()
	{
		log.warning( "Base class doAction called" ) ;
		return false ;
	}

	/**
	 * @return true until stopRunning() has been called.
	 */
	public boolean doKeepRunning()
	{
		return keepRunning ;
	}

	/**
	 * @return The name given to the constructor.
	 */
	public String getThreadName()
	{
		return threadName ;
	}

	/**
	 * Text to add to this thread's line in the orchestrator's status update, normally the number of jobs waiting.
	 * @return A non-null string; blank means nothing to add.
	 */
	public String getUpdateString()
	{
		return "" ;
	}

	/**
	 * @return true if this thread is processing a job.
	 */
	public boolean isWorkInProgress()
	{
		return workInProgress ;
	}

	/**
	 * @param workInProgress true when starting a job, false when finished with it.
	 */
	public void setWorkInProgress( final boolean workInProgress )
	{
		this.workInProgress = workInProgress ;
	}

	/**
	 * Ask the thread to stop. It finishes its current job first; use join() to wait for that.
	 */
	public void stopRunning()
	{
		keepRunning = false ;
	}

	/**
	 * @return The thread name.
	 */
	public String toString()
	{
		return getThreadName() ;
	}
}
