package run_ffmpeg;

import com.google.gson.Gson;

/**
 * A movie whose TMDB id has been decided and whose folder is ready to be renamed.
 *
 * <p>Supported workflow: movie choice. Stored in action_mademoviechoice, written by UpdateNamesWithTMDB and by the
 *  movie_choice web app, and consumed by WorkflowStageThread_MadeMovieChoice. The web app writes these field names
 *  directly, so do not rename them here alone.</p>
 */
public class JobRecord_MadeMovieChoice
{
	/// Full path to the movie's folder.
	public String inputDirectoryAbsolutePath = "" ;
	/// The id of the movie in The Movie Database.
	public Long tmdbID = null ;
	
	/**
	 * Default public constructor mandatory for serialization.
	 */
	public JobRecord_MadeMovieChoice()
	{}

	/**
	 * @param inputDirectoryAbsolutePath Full path to the movie's folder.
	 * @param tmdbID The id of the movie in The Movie Database.
	 */
	public JobRecord_MadeMovieChoice( final String inputDirectoryAbsolutePath, final Long tmdbID )
	{
		this.inputDirectoryAbsolutePath = inputDirectoryAbsolutePath ;
		this.tmdbID = tmdbID ;
	}
	
	/**
	 * @return Full path to the movie's folder.
	 */
	public String getInputDirectoryAbsolutePath()
	{
		return inputDirectoryAbsolutePath ;
	}

	/**
	 * @return The id of the movie in The Movie Database.
	 */
	public Long getTmdbID()
	{
		return tmdbID ;
	}

	/**
	 * @param movieID Full path to the movie's folder (despite the parameter name).
	 */
	public void setInputDirectoryAbsolutePath( String movieID )
	{
		this.inputDirectoryAbsolutePath = movieID ;
	}

	/**
	 * @param tmdbID The id of the movie in The Movie Database.
	 */
	public void setTmdbID( Long tmdbID )
	{
		this.tmdbID = tmdbID ;
	}

	/**
	 * @return This record as JSON.
	 */
	public String toString()
	{
		Gson gsonRequest= new Gson() ;
		final String jsonRequest = gsonRequest.toJson( this ) ;
		return jsonRequest.toString() ;
	}
}
