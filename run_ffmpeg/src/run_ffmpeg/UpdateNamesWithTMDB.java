package run_ffmpeg;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.logging.Logger;

import com.google.common.base.Preconditions;
import com.mongodb.client.MongoCollection;

import run_ffmpeg.TheMovieDB.TheMovieDB;
import run_ffmpeg.TheMovieDB.TheMovieDB_findResponse;
import run_ffmpeg.TheMovieDB.TheMovieDB_searchResponse;
import run_ffmpeg.TheMovieDB.TheMovieDB_searchResult;

/**
 * Finds movie folders that have no {tmdb-...} tag and looks up the matching entry in The Movie Database (TMDB).
 * It renames nothing itself; it only creates jobs for the steps that follow.
 *
 * <p>Supported workflow: movie choice (the loader that comes before the first stage).</p>
 * <pre>
 * Folder has an IMDB id         -> exact match  -> action_mademoviechoice (renamed by WorkflowStageThread_MadeMovieChoice)
 * Otherwise                    -> name search  -> action_makemoviechoice (the user picks in the movie_choice web app)
 * </pre>
 *
 * <p>NOTE: existing jobs are not checked, so running this again before they are handled creates duplicates.</p>
 */
public class UpdateNamesWithTMDB
{
	/// Setup the logging subsystem
	protected Logger log = null ;
	/// Shared helper object.
	protected Common common = null ;

	/// File name to which to log activities for this application.
	private static final String logFileName = "log_update_names_with_tmdb.txt" ;

	/// Client for the TMDB web service.
	protected TheMovieDB theMovieDB = null ;
	/// Database connection that provides the job queues.
	protected MoviesAndShowsMongoDB masMDB = null ;
	/// Movies that need the user to choose between possible matches.
	protected MongoCollection< JobRecord_MakeMovieChoice > makeMovieChoiceCollection = null ;
	/// Movies whose match is certain and are ready to be renamed.
	protected MongoCollection< JobRecord_MadeMovieChoice > madeMovieChoiceCollection = null ;
	
	/**
	 * Setup the logger, the TMDB client and the job queues.
	 */
	public UpdateNamesWithTMDB()
	{
		log = Common.setupLogger( logFileName, this.getClass().getName() ) ;
		common = new Common( log ) ;
		theMovieDB = new TheMovieDB( log, common ) ;
		masMDB = new MoviesAndShowsMongoDB( log ) ;
		makeMovieChoiceCollection = masMDB.getAction_MakeMovieChoiceCollection() ;
		madeMovieChoiceCollection = masMDB.getAction_MadeMovieChoiceCollection() ;
	}

	/**
	 * Program entry point. Takes no arguments; choose the folders in execute().
	 * @param args Unused.
	 */
	public static void main( final String[] args )
	{
		(new UpdateNamesWithTMDB()).execute() ;
	}

	/**
	 * Check every movie folder in the chosen top level folders.
	 */
	public void execute()
	{
		List< String > topLevelDirectories = new ArrayList< String >() ;
		topLevelDirectories.add( "\\\\skywalker\\Media\\Movies" ) ;
		//topLevelDirectories.add( "\\\\skywalker\\Media\\Test" ) ;

		List< File > directoriesToUpdate = getAllMovieDirectories( topLevelDirectories ) ;
		directoriesToUpdate.forEach( directoryToUpdate -> { updateDirectory( directoryToUpdate ); } ) ;
		
		log.info( "Shutdown complete." ) ;
	}

	/**
	 * Decide whether one folder is a movie or a tv show, and look it up if its tag is missing.
	 * @param directoryToUpdate The folder of one movie or tv show.
	 */
	public void updateDirectory( final File directoryToUpdate )
	{
		Preconditions.checkArgument( directoryToUpdate != null ) ;
		Preconditions.checkArgument( directoryToUpdate.isDirectory() ) ;

		DirectoryNamePattern dnp = new DirectoryNamePattern( log, directoryToUpdate ) ;
		if( dnp.isMovie() && !dnp.hasTmdbInfo() )
		{
			updateMovieDirectory( directoryToUpdate, dnp ) ;
		}
		else if( dnp.isTVShow() && !dnp.hasTvdbInfo() )
		{
			updateTVDirectory( directoryToUpdate, dnp ) ;
		}
	}

	/**
	 * Look up one movie and create the job for the next step.
	 * @param directoryToUpdate The movie's folder.
	 * @param dnp The parsed name of that folder.
	 */
	public void updateMovieDirectory( final File directoryToUpdate, final DirectoryNamePattern dnp )
	{
		Preconditions.checkArgument( directoryToUpdate != null ) ;
		Preconditions.checkArgument( dnp != null ) ;
		Preconditions.checkArgument( directoryToUpdate.isDirectory() ) ;

		if( dnp.hasTmdbInfo() )
		{
			return ;
		}
		// PC: Valid movie directory that is missing tmdb info.

		// An IMDB id identifies exactly one movie, so the user does not need to choose.
		// If TMDB has no movie for that id, getFirst() throws, which is logged below, and no job is created.
		if( dnp.hasImdbInfo() )
		{
			log.info( "Searching by imdbInfo for movie " + dnp.getShowOrMovieName() + ", imdbInfo: " + dnp.getImdbInfo() ) ;
			try
			{
				// Use the imdb info to find the movie info.
				TheMovieDB_findResponse findResponse = theMovieDB.findByIMDBId( dnp.getImdbInfo() ) ;
				if( null == findResponse )
				{
					log.info( "Unable to find results for movie " + dnp.getShowOrMovieName() + ", imdbInfo: " + dnp.getImdbInfo() ) ;
					return ;
				}
				log.info( "findResponse: " + findResponse.toString() ) ;
				// Got the movie information by searching for the imdb info.
				// Update the movie info with the tmbd info
				dnp.setTmdbInfo( Long.toString( findResponse.movie_results.getFirst().id ) ) ;
				
				// Add to workflow collection
				JobRecord_MadeMovieChoice madeMovieChoice = new JobRecord_MadeMovieChoice( directoryToUpdate.getAbsolutePath(),
						findResponse.movie_results.getFirst().id ) ;
				madeMovieChoiceCollection.insertOne( madeMovieChoice ) ;
			}
			catch( Exception theException )
			{
				log.warning( "Exception searching for movie " + dnp.getShowOrMovieName() + ", imdbInfo: " + dnp.getImdbInfo()
				+ ", exception: " + theException.toString() ) ;
			}
			return ;
		}

		// Else -- no IDs with which to search. Need to do a keyword search.
		TheMovieDB_searchResponse searchResponse = theMovieDB.searchMovieByNameAndYear( dnp.getShowOrMovieName(), dnp.getYear() ) ;
		log.info( "Found " + searchResponse.total_results + " results for " + dnp.getAbsolutePath() ) ;
		log.info( searchResponse.toString() ) ;
		
		// Build the object to be posted to the database for user choice.
		JobRecord_MakeMovieChoice movieChoice = new JobRecord_MakeMovieChoice( directoryToUpdate, dnp.getShowOrMovieName() ) ;
		
		// For each movie in searchResponse, create a URL for the poster and add it to the movieChoice
		// Even a single search result goes to the user, because a name match is not certain.
		for( TheMovieDB_searchResult searchResult : searchResponse.results )
		{
			final String posterUrl = theMovieDB.getPosterBaseURI() + searchResult.poster_path ;
			movieChoice.addPair( new ConcretePair_StringLong(posterUrl, searchResult.id ) ) ;
		}
		makeMovieChoiceCollection.insertOne( movieChoice ) ;
	}
	
	/**
	 * Look up one tv show.
	 * NOTE: this currently has no effect. updateDirectory() only calls it for shows without a tvdb tag, while the code
	 *  below only acts on shows that have one. It also does not create a job.
	 * @param directoryToUpdate The tv show's folder.
	 * @param dnp The parsed name of that folder.
	 */
	public void updateTVDirectory( final File directoryToUpdate, final DirectoryNamePattern dnp )
	{
		Preconditions.checkArgument( directoryToUpdate != null ) ;
		Preconditions.checkArgument( dnp != null ) ;
		Preconditions.checkArgument( directoryToUpdate.isDirectory() ) ;

		if( dnp.hasTmdbInfo() )
		{
			return ;
		}
		// PC: Valid tv show directory that is missing tmdb info.

		if( dnp.hasTvdbInfo() )
		{
			log.info( "Searching by tvdb for tv show " + dnp.getShowOrMovieName() + ", tvdbInfo: " + dnp.getTvdbInfo() ) ;
			try
			{
				// Use the tvdb info to find the movie info.
				TheMovieDB_findResponse findResponse = theMovieDB.findByIMDBId( dnp.getImdbInfo() ) ;
				if( null == findResponse )
				{
					log.info( "Unable to find results for tv show " + dnp.getShowOrMovieName() + ", tvdbInfo: " + dnp.getTvdbInfo() ) ;
					return ;
				}
				log.info( "findResponse: " + findResponse.toString() ) ;
				
				// Got a tv show response; update the dnp with this information
				dnp.setTvdbInfo( Long.toString( findResponse.tv_results.getFirst().id ) ) ;
			}
			catch( Exception theException )
			{
				log.warning( "Exception searching for tv show " + dnp.getShowOrMovieName() + ", tvdbInfo: " + dnp.getTvdbInfo()
				+ ", exception: " + theException.toString() ) ;
			}
			return ;
		}
	}

	/**
	 * List the folders directly inside each of the given folders. Folders that do not exist are skipped.
	 * @param directoryNamesToUpgrade The top level folders, such as "\\\\skywalker\\Media\\Movies".
	 * @return A non-null list with one entry per movie folder, although it may be empty.
	 */
	public List< File > getAllMovieDirectories( final List< String > directoryNamesToUpgrade )
	{
		Preconditions.checkArgument( directoryNamesToUpgrade != null ) ;

		List< File > directoriesToUpdate = new ArrayList< File >() ;

		for( String directoryNameToUpgrade : directoryNamesToUpgrade )
		{
			final File topLevelDirectory = new File( directoryNameToUpgrade ) ;
			if( !topLevelDirectory.exists() || !topLevelDirectory.isDirectory() )
			{
				continue ;
			}
			// PC: TLD exists and is a directory
			final File[] subDirectories = topLevelDirectory.listFiles( File::isDirectory ) ;
			directoriesToUpdate.addAll( Arrays.asList( subDirectories ) ) ;
		}
		return directoriesToUpdate ;		
	}
}
