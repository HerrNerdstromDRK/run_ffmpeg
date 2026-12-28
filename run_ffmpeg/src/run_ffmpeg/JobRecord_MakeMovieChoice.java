package run_ffmpeg;

import java.io.File;
import java.util.ArrayList;

import com.google.gson.Gson;

/**
 * Used to encapsulate the choices for a movie -- does the requested movie refer to movie A, or movie B?
 *
 * <p>Supported workflow: movie choice. Stored in action_makemoviechoice by UpdateNamesWithTMDB. The movie_choice web app
 *  reads it, shows the posters, and replaces it with a JobRecord_MadeMovieChoice once the user has picked one. The
 *  WorkflowOrchestrator does not use this record.</p>
 */
public class JobRecord_MakeMovieChoice
{
	/// Full path to the movie's folder.
	public String inputDirectoryAbsolutePath = "" ;
	/// The movie's name without the year or any tags.
	public String baseName = "" ;
	/// The possible matches. Each pair is < posterUrl, tmdbID >
	public ArrayList< ConcretePair_StringLong > posterUrls = new ArrayList< ConcretePair_StringLong >() ;
	
	/**
	 * Default public constructor mandatory for serialization.
	 */
	public JobRecord_MakeMovieChoice()
	{}
	
	/**
	 * Create a record with no choices yet; add them with addPair().
	 * @param inputDirectory The movie's folder.
	 * @param baseName The movie's name without the year or any tags.
	 */
	public JobRecord_MakeMovieChoice( final File inputDirectory, final String baseName )
	{
		inputDirectoryAbsolutePath = inputDirectory.getAbsolutePath() ;
		this.baseName = baseName ;
	}
	
	/**
	 * Add one possible match.
	 * @param pair The poster URL and the TMDB id of the match.
	 */
	public void addPair( ConcretePair_StringLong pair )
	{
		posterUrls.add( pair ) ;
	}
	
	/**
	 * @return This record as JSON.
	 */
	public String toString()
	{
		Gson toStringGson = new Gson() ;
		final String objectToString = toStringGson.toJson( this ) ;
		return objectToString.toString() ;
	}
}
