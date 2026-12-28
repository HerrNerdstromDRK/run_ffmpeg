package run_ffmpeg;

import java.io.File;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.*;
import java.util.List;
import java.util.logging.Logger;

import com.mongodb.client.MongoCollection;

/**
 * Movie choice stage: adds the {tmdb-...} tag to a movie's folder and to the files inside it that share its name.
 *
 * <p>Supported workflow: movie choice (last stage).</p>
 * <pre>
 * Input queue:  action_mademoviechoice, filled by
 *                 UpdateNamesWithTMDB when an IMDB id identifies the movie exactly, and by
 *                 the movie_choice web app once the user has picked from several possible movies
 * Output queue: none
 * </pre>
 *
 * <p>Example: "Mr. Deeds (2002)\Mr. Deeds (2002).en.srt" becomes
 *  "Mr. Deeds (2002) {tmdb-2022}\Mr. Deeds (2002) {tmdb-2022}.en.srt".</p>
 *
 * <p>Nothing is ever overwritten or deleted: a rename whose target already exists fails and is logged.</p>
 */
public class WorkflowStageThread_MadeMovieChoice extends WorkflowStageThread
{
	/// The queue of movies whose TMDB id has been decided.
	protected transient MongoCollection< JobRecord_MadeMovieChoice > madeMovieChoiceCollection = null ;

	/**
	 * @param threadName Name to use in log messages.
	 * @param log Logger to share.
	 * @param common Shared helper object.
	 * @param masMDB Shared database connection.
	 */
	public WorkflowStageThread_MadeMovieChoice( final String threadName, Logger log, Common common, MoviesAndShowsMongoDB masMDB )
	{
		super( threadName, log, common, masMDB ) ;
		initObject() ;
	}

	/**
	 * Connect to the movie choice job queue.
	 */
	private void initObject()
	{
		madeMovieChoiceCollection = masMDB.getAction_MadeMovieChoiceCollection() ;
	}

	/**
	 * Take one decided movie from the queue and rename its files and folder.
	 * @return true if a movie was handled, including one that already had its tag or whose rename failed; false if the
	 *  queue was empty or the folder does not exist.
	 */
	public boolean doAction()
	{
		// Find and remove in one atomic step, so no other thread or computer can take the same job.
		final JobRecord_MadeMovieChoice madeMovieChoiceRecord = madeMovieChoiceCollection.findOneAndDelete( null ) ;
		if( null == madeMovieChoiceRecord )
		{
			// No more entries left to process.
			return false ;
		}
		setWorkInProgress( true ) ;

		final String inputDirectoryAbsolutePath = madeMovieChoiceRecord.getInputDirectoryAbsolutePath() ;
		final File inputDirectoryFile = new File( inputDirectoryAbsolutePath ) ;
		if( !inputDirectoryFile.exists() || !inputDirectoryFile.isDirectory() )
		{
			log.warning( "Error with inputDirectoryFile: " + inputDirectoryFile.getAbsolutePath() ) ;
			setWorkInProgress( false ) ;
			return false ;
		}
		
//		final String oldDirectoryName = inputDirectoryFile.getName() ;
		DirectoryNamePattern dnp = new DirectoryNamePattern( log, inputDirectoryFile ) ;
		
		// Possible that the directory has already been corrected by another process, so double
		// check if it actually needs to be fixed.
		if( dnp.hasTmdbInfo() )
		{
			// Already in good order
			setWorkInProgress( false ) ;
			return true ;
		}
		
		final Long tmdbID = madeMovieChoiceRecord.getTmdbID() ;
		dnp.setTmdbInfo( Long.toString( tmdbID ) ) ;
		dnp.setHasTmdbInfo( true ) ;
		// The name is rebuilt from the parts that DirectoryNamePattern recognized, in a fixed order. Anything it did not
		// recognize is missing from the new name.
		final String newDirectoryName = dnp.getDirectoryName() ;
		log.info( "newDirectoryName: " + newDirectoryName ) ;
		
		// Replace all files in the directory that match the show or movie name with the updated name, then
		// change the name of the directory itself.
		// Rename the files first, while their current path is still valid.
		final Path oldTargetDirectoryPath = Paths.get( inputDirectoryFile.getAbsolutePath() ) ;

		// Find the matching files. It needs to be against the most specific name possible so I avoid catching similar files.
		// For example, Zoolander.* matches to Zoolander-behindthescenes. Instead, search for "Zoolander (2001) {imdb-...}"
		final List< File > matchingFiles = common.findFilesThatStartWith( inputDirectoryAbsolutePath, inputDirectoryFile.getName() ) ; 
		for( File matchingFile : matchingFiles )
		{
			final String oldFileName = matchingFile.getName() ;
			
			// Replace the old name with the new name
			// The intent here is to keep all of the suffixes (.en.srt, .en.8.srt, .mkv, .mp4, etc.) and replace everything in the
			//  filename leading up to the extension.
			// Every matching file starts with the old directory name, so strip exactly that prefix.
			// (Splitting at the first '.' broke titles that contain a dot, such as "Mr. Deeds (2002)".)
			final String extensions = oldFileName.substring( inputDirectoryFile.getName().length() ) ;
			final String newFileName = newDirectoryName + extensions ;
			Path newFilePath = oldTargetDirectoryPath.resolve( newFileName ) ;
			
			log.info( "Renaming file from " + matchingFile.getAbsolutePath() + " to " + newFilePath.toString() ) ;
			if( !common.getTestMode() )
			{
				try
				{
					// No REPLACE_EXISTING, so this throws rather than overwrite another file.
					Files.move( matchingFile.toPath(), newFilePath ) ;
				}
				catch( Exception theException )
				{
					// Keep going: the remaining files and the folder are still renamed, so check the log for files left behind.
					log.warning( "Error renaming file: " + theException.toString() ) ;
				}
			}			
		} // for( matchingFilePath )
		
		// Now rename the folder
		final Path parentDirectoryPath = oldTargetDirectoryPath.getParent() ;
		final String parentDirectoryPathString = parentDirectoryPath.toString() ;
		final String newDirectoryPathString = common.addPathSeparatorIfNecessary( parentDirectoryPathString ) + newDirectoryName ;
		final File newDirectoryFile = new File( newDirectoryPathString ) ;
		final Path newDirectoryPath = newDirectoryFile.toPath() ;
		
		log.info( "Renaming directory from " + oldTargetDirectoryPath.toString() + " to " + newDirectoryPath.toString() ) ;
		if( !common.getTestMode() )
		{
			try
			{
				Files.move( oldTargetDirectoryPath, newDirectoryPath ) ;
			}
			catch( Exception theException )
			{
				log.warning( "Failed to rename directory: " + theException.toString() ) ;
			}
		}
		
		setWorkInProgress( false ) ;
		return true ;
	}

	/**
	 * @return The number of movies waiting to be renamed.
	 */
	@Override
	public String getUpdateString()
	{
		return "Database size: " + madeMovieChoiceCollection.countDocuments() ;
	}
}
