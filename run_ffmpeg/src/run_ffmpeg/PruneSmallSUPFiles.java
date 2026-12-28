package run_ffmpeg;

import java.io.File;
import java.util.List;
import java.util.logging.Logger;

/**
 * Removes .sup files that are too small to contain real subtitles, leaving an "Empty" .srt marker in place of each.
 * The marker tells the rest of the workflow, and later runs, that the subtitle has already been dealt with.
 *
 * <p>Supported workflows:</p>
 * <ul>
 * <li>Subtitles: WorkflowStageThread_ExtractSubtitle calls pruneFolder() after each extraction, so that worthless
 *  .sup files never reach the OCR queue.</li>
 * <li>Standalone: main() checks the whole media library. It runs in test mode, see run().</li>
 * </ul>
 */
public class PruneSmallSUPFiles
{
	/// Setup the logging subsystem
	private transient Logger log = null ;
	/// Shared helper object, used here for file searches and the test mode flag.
	private transient Common common = null ;

	/// File name to which to log activities for this application.
	private final String logFileName = "log_prune_small_sup_files.txt" ;

	/// If the file by the given name is present, stop this processing at the
	/// next iteration of the main loop.
	private final String stopFileName = "C:\\Temp\\stop_prune_small_sup_files.txt" ;

	/// The minimum size, in bytes, of a .sup file to keep
	private final long minimalValidFileSize = 1000 ;

	/// The list of extensions to prune for size.
	private final String[] extensionsToPrune = { ".sup" } ;

	/**
	 * Setup the logger and helpers. Inside another program, this reuses that program's logger.
	 */
	public PruneSmallSUPFiles()
	{
		log = Common.setupLogger( getLogFileName(), this.getClass().getName() ) ;
		common = new Common( log ) ;
	}

	/**
	 * Program entry point for checking the whole media library.
	 * @param args Unused.
	 */
	public static void main( String[] args )
	{
		PruneSmallSUPFiles pssf = new PruneSmallSUPFiles() ;
		pssf.run() ;
	}

	/**
	 * Check every media folder.
	 * This turns on test mode, so no .sup file is deleted. The "Empty" .srt markers ARE still written.
	 */
	public void run()
	{
		common.setTestMode( true ) ;

		int numDeleted = 0 ;
		List< String > foldersToPrune = Common.getAllMediaFolders() ;
		log.info( "Pruning: " + foldersToPrune.toString() ) ;

		for( String folderToPrune : foldersToPrune )
		{
			if( !shouldKeepRunning() )
			{
				log.info( "Shutting down in loop" ) ;
				break ;
			}
			numDeleted += pruneFolder( folderToPrune, getExtensionsToPrune() ) ;
		}

		log.info( "Shut down. Deleted " + numDeleted + " files." ) ;
	} // run()

	/**
	 * Prune one folder and its subfolders, using the default extensions (.sup).
	 * @param folderToPrune The folder to check.
	 * @return The number of empty srt files created.
	 */
	public int pruneFolder( final String folderToPrune )
	{
		return pruneFolder( folderToPrune, getExtensionsToPrune() ) ;
	}

	/**
	 * Replace each file that is too small with an empty srt file. Subfolders are included.
	 * In test mode the small files are kept, but the empty srt files are still written.
	 * @param folderToPrune The folder to check.
	 * @param extensionsToPrune The extensions to check. Matching files may be deleted, so never include a video extension.
	 * @return The number of empty srt files created.
	 */
	public int pruneFolder( final String folderToPrune, final String[] extensionsToPrune )
	{
		int numReplaced = 0 ;
		
		List< File > filesToPrune = common.getFilesInDirectoryByExtension( folderToPrune, extensionsToPrune ) ;
		log.info( "Checking " + filesToPrune.size() + " files in folder " + folderToPrune ) ;

		for( File fileToPrune : filesToPrune )
		{
			if( fileToPrune.length() < getMinimalValidFileSize() )
			{
				// File too small.
				// Build an empty srt file for this file.
				log.info( "Building empty srt file for " + fileToPrune.getAbsolutePath()
					+ ", size: " + fileToPrune.length()
					+ " less than minimum " + getMinimalValidFileSize() ) ;

				// Replace .sup with .srt
				final String srtFileName = Common.replaceExtension( fileToPrune.getName(), "srt" ) ;
				final File srtFile = new File( fileToPrune.getParentFile(), srtFileName ) ;
				
				SRTFileUtils srtFileUtils = new SRTFileUtils( log, common ) ;
				srtFileUtils.writeEmptySRTFile( srtFile ) ;
				
				++numReplaced ;
				
				if( !common.getTestMode() )
				{
					fileToPrune.delete() ;
				}
			} // if( < length )
		} // for( fileToPrune )
		
		return numReplaced ;
	} // pruneFolder()

	/**
	 * @return false if the stop file exists.
	 */
	public boolean shouldKeepRunning()
	{
		return !common.shouldStopExecution( stopFileName ) ;
	}

	/**
	 * @return The default list of extensions to check.
	 */
	public String[] getExtensionsToPrune()
	{
		return extensionsToPrune ;
	}

	/**
	 * @return The name of this application's log file.
	 */
	public String getLogFileName()
	{
		return logFileName ;
	}

	/**
	 * @return The minimum size, in bytes, of a file to keep.
	 */
	public long getMinimalValidFileSize()
	{
		return minimalValidFileSize ;
	}

	/**
	 * @return The full path of the file whose presence requests a shutdown.
	 */
	public String getStopFileName()
	{
		return stopFileName ;
	}
}
