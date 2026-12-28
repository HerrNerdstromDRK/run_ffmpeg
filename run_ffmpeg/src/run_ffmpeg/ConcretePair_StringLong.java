package run_ffmpeg;

import com.google.gson.Gson;

/**
 * A pair of values with fixed types, so that MongoDB can store it without needing to know about generic types.
 *
 * <p>Supported workflow: movie choice. Each JobRecord_MakeMovieChoice holds one of these per possible match.</p>
 *
 * <p>NOTE: there is no default constructor. Java only writes these records; the movie_choice web app reads them. Reading
 *  them back in Java would require adding one.</p>
 */
public class ConcretePair_StringLong
{
	/// For movie choices: the URL of the movie's poster.
	protected String left = null ;
	/// For movie choices: the TMDB id of the movie.
	protected Long right = null ;
	
	/**
	 * @param left The first value.
	 * @param right The second value.
	 */
	public ConcretePair_StringLong( String left, Long right )
	{
		this.left = left ;
		this.right = right ;
	}

	/**
	 * @return The first value.
	 */
	public String getLeft()
	{
		return left ;
	}

	/**
	 * @return The second value.
	 */
	public Long getRight()
	{
		return right ;
	}
	
	/**
	 * @param left The first value.
	 */
	public void setLeft( String left )
	{
		this.left = left ;
	}
	
	/**
	 * @param right The second value.
	 */
	public void setRight( Long right )
	{
		this.right = right ;
	}
	
	/**
	 * @return This pair as JSON.
	 */
	public String toString()
	{
		Gson toStringGson = new Gson() ;
		final String objectToString = toStringGson.toJson( this ) ;
		return objectToString.toString() ;
	}
}
