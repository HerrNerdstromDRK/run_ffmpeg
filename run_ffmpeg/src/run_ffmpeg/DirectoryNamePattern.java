package run_ffmpeg;

import java.io.File;
import java.util.Set;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.google.common.base.Preconditions;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

/**
 * Parses the name of a movie or tv show folder into its parts, and builds a folder name from those parts.
 *
 * <p>The expected form is a name and a year, plus any of these optional tags in any order:</p>
 * <pre>
 * The Name (2003) {imdb-1234567} {tmdb-12345} {tvdb-12345} {edition-4K}
 * </pre>
 *
 * <p>Supported workflow: movie choice. UpdateNamesWithTMDB uses it to see which tags are missing, and
 *  WorkflowStageThread_MadeMovieChoice uses it to add the tmdb tag and build the new name.</p>
 *
 * <p>IMDB ids are accepted with or without the leading "tt", and are kept exactly as written.</p>
 *
 * <p>getDirectoryName() only returns what was recognized, so an unexpected tag is missing from the new name. In
 *  particular, an edition may only contain letters, digits, commas and spaces.</p>
 */
public class DirectoryNamePattern
{
	/// The folder whose name is parsed.
	protected transient File inputDirectory = null ;
	/// Logger shared with the caller.
	protected transient Logger log = null ;
	/// File name to which to log activities when run through main().
	protected static final transient String logFileName = "log_directorynamepattern.txt" ;

	/// true if the folder appears to be a tv show, meaning that it has at least one subfolder.
	protected boolean isTVShow = false ;
	/// true if the folder appears to be a movie, meaning that it has no subfolders.
	protected boolean isMovie = false ;
	/// true if an {edition-...} tag is present.
	protected boolean hasEditionInfo = false ;
	/// true if an {imdb-...} tag is present.
	protected boolean hasImdbInfo = false ;
	/// true if a {tmdb-...} tag is present.
	protected boolean hasTmdbInfo = false ;
	/// true if a {tvdb-...} tag is present.
	protected boolean hasTvdbInfo = false ;
	/// The edition, such as "4K Extended". Empty if there is none.
	protected String editionInfo = "" ;

	/// The IMDB id as written in the name, such as "tt1234567" or "1234567". Empty if there is none.
	protected String imdbInfo = "" ;
	/// The Movie Database id. Empty if there is none.
	protected String tmdbInfo = "" ;
	/// The TV Database id. Empty if there is none.
	protected String tvdbInfo = "" ;
	/// The name without the year or tags.
	protected String showOrMovieName = "" ;
	/// The four digit year of release.
	protected String year = "" ;

	/**
	 * Parse the name of the given folder.
	 * @param log Logger to share.
	 * @param inputDirectory Must be the full path to an existing directory for a movie or tv show. For a tv show, it must be
	 *  to the top level directory of the show, (not a Season directory).
	 */
	public DirectoryNamePattern( Logger log, File inputDirectory )
	{
		Preconditions.checkArgument( log != null ) ;
		Preconditions.checkArgument( inputDirectory != null ) ;
		Preconditions.checkArgument( inputDirectory.exists() ) ;
		Preconditions.checkArgument( inputDirectory.isDirectory() ) ;

		this.log = log ;
		this.inputDirectory = inputDirectory ;

		parseInputDirectory() ;
	}

	/**
	 * Determine whether this is a movie or a tv show, then find each part of the name with its own pattern.
	 * If there is no name and year, the problem is logged and every part is left empty.
	 */
	private void parseInputDirectory()
	{
		// inputDirectory is the full path to the movie or tv show top folder.
		// The last segment of the path may have different optional arguments
		// \\skywalker\\Media\\Movies\\2 Fast 2 Furious (2003)
		// 2 Fast 2 Furious (2003) {edition-4K}
		// A Beautiful Day In The Neighborhood (2019) {imdb-3224458}
		// An Uncommon Grace (2017) {imdb-6173488} {tvdb-28960}
		// Big Mommas Like Father Like Son (2011) {edition-Extended} {imdb-1464174}
		// The Lord Of The Rings The Return Of The King {edition-4K Extended} (2003)
		// 24 (2001) {imdb-0285331} {tvdb-76290}

		// Each tv show is expected to have at least one subdirectory, so I will use that, albeit
		// inconclusive, metric to determine if I'm dealing with a tv show or movie.

		// First, determine if this is a tv show or movie.
		if( hasSubDirectories( getInputDirectory() ) )
		{
			setTVShow( true ) ;
		}
		else
		{
			setMovie( true ) ;
		}

		// baseName will hold the full string of movie/tv show with all of the extras (imdb/tvdb/edition/etc.)
		final String baseName = getInputDirectory().getName().trim() ;

		/// I struggled for a while to create a singled regex pattern that would everything I need.
		/// In the end, I must admit defeat in favor of something much simpler that just works.
		/// I tried placing these at object scope but apparently I cannot reuse Patterns
		final Pattern nameAndYearPattern = Pattern.compile( "(?<name>[^()]+)\\s+\\((?<year>[\\d]{4})\\)\\s*" ) ;
		final Pattern editionInfoPattern = Pattern.compile( "(\\{edition-(?<editionInfo>[a-zA-Z0-9, ]+)\\})" ) ;
		final Pattern imdbInfoPattern = Pattern.compile( "(\\{imdb-(?<imdbInfo>(?:tt)?\\d+)\\})" ) ;
		final Pattern tmdbInfoPattern = Pattern.compile( "(\\{tmdb-(?<tmdbInfo>(\\d+))\\})" ) ;
		final Pattern tvdbInfoPattern = Pattern.compile( "(\\{tvdb-(?<tvdbInfo>(\\d+))\\})" ) ;
		
		// (?<name>[^()]+)\s+\((?<year>[\d]{4})\)\s*(?:(?:(\{tmdb-(?<tmdbInfo>[\d]+)\})\s*)?(?:(\{edition-(?<editionInfo>[a-zA-Z0-9 ]+)\})\s*)?(?:(\{imdb-(?<imdbInfo>[\d]+)\})\s*)?(?:(\{tvdb-(?<tvdbInfo>[\d]+)\})\s*)?)?
//		final Pattern thePattern = Pattern.compile( "(?<name>[^()]+)\\s*\\((?<year>[\\d]{4})\\)\\s*((\\{edition-(?<editionInfo>[a-zA-Z0-9 ]+)\\})?\\s*(\\{imdb-(?<imdbInfo>\\d+)\\})?\\s*(\\{tmdb-(?<tmdbInfo>\\d+)\\})?\\s*(\\{tvdb-(?<tvdbInfo>\\d+)\\})?)?" ) ;
		final Matcher nameAndYearMatcher = nameAndYearPattern.matcher( baseName ) ;
		if( !nameAndYearMatcher.find() )
		{
			// This is a mandatory group so this is an error
			log.warning( "Unable to find name/year in baseName: " + baseName ) ;
			return ;
		}
		// PC: Name and year present
		setShowOrMovieName( nameAndYearMatcher.group( "name" ).trim() ) ;
		setYear( nameAndYearMatcher.group( "year" ) ) ;
		
		final Matcher editionInfoMatcher = editionInfoPattern.matcher( baseName ) ;
		if( editionInfoMatcher.find() )
		{
			setEditionInfo( editionInfoMatcher.group( "editionInfo" ) ) ;
			setHasEditionInfo( true ) ;
		}
		final Matcher imdbInfoMatcher = imdbInfoPattern.matcher( baseName ) ;
		if( imdbInfoMatcher.find() )
		{
			setImdbInfo( imdbInfoMatcher.group( "imdbInfo" ) ) ;
			setHasImdbInfo( true ) ;
		}
		final Matcher tmdbInfoMatcher = tmdbInfoPattern.matcher( baseName ) ;
		if( tmdbInfoMatcher.find() )
		{
			setTmdbInfo( tmdbInfoMatcher.group( "tmdbInfo" ) ) ;
			setHasTmdbInfo( true ) ;
		}
		final Matcher tvdbInfoMatcher = tvdbInfoPattern.matcher( baseName ) ;
		if( tvdbInfoMatcher.find() )
		{
			setTvdbInfo( tvdbInfoMatcher.group( "tvdbInfo" ) ) ;
			setHasTvdbInfo( true ) ;
		}
	}

	/**
	 * Program entry point, used to try the parser on the folders in the Test share.
	 * @param args Unused.
	 */
	public static void main( final String[] args )
	{
		Logger log = Common.setupLogger( logFileName, "DirectoryNamePattern" ) ;

		final File testDir = new File( "\\\\skywalker\\Media\\Test" ) ;
		Set< File > testDirectories = Stream.of( testDir.listFiles() )
				.filter( file -> file.isDirectory() )
				.collect( Collectors.toSet() ) ;
		log.info( "Will check these directories: " + testDirectories.toString() ) ;

		for( File inputDirFile : testDirectories )
		{
			log.info( "inputDirFile: " + inputDirFile.getAbsolutePath() ) ;
			DirectoryNamePattern dnp = new DirectoryNamePattern( log, inputDirFile ) ;
			log.info( dnp.toString() ) ;
		}
	}

	/**
	 * @return Full path to the folder.
	 */
	public String getAbsolutePath()
	{
		return inputDirectory.getAbsolutePath() ;
	}

	/**
	 * Build a folder name from the current parts, always in the order imdb, tmdb, tvdb, edition.
	 * @return The folder name, without its path.
	 */
	public String getDirectoryName()
	{
		String dirName = getShowOrMovieName()
				+ " (" + getYear() + ")"
				+ (hasImdbInfo() ? (" {imdb-" + getImdbInfo() + "}") : "")
				+ (hasTmdbInfo() ? (" {tmdb-" + getTmdbInfo() + "}") : "") 
				+ (hasTvdbInfo() ? (" {tvdb-" + getTvdbInfo() + "}") : "")
				+ (hasEditionInfo() ? (" {edition-" + getEditionInfo() + "}") : "") ;
		return dirName ;
	}

	/**
	 * @return The edition, or an empty string.
	 */
	public String getEditionInfo()
	{
		return editionInfo;
	}

	/**
	 * @return The IMDB id, or an empty string.
	 */
	public String getImdbInfo()
	{
		return imdbInfo;
	}

	/**
	 * @return The folder whose name was parsed.
	 */
	public File getInputDirectory()
	{
		return inputDirectory ;
	}

	/**
	 * @return The name of the log file used by main().
	 */
	public static String getLogfilename()
	{
		return logFileName;
	}

	/**
	 * @return The name without the year or tags.
	 */
	public String getShowOrMovieName()
	{
		return showOrMovieName;
	}

	/**
	 * @return The Movie Database id, or an empty string.
	 */
	public String getTmdbInfo()
	{
		return tmdbInfo;
	}

	/**
	 * @return The TV Database id, or an empty string.
	 */
	public String getTvdbInfo()
	{
		return tvdbInfo;
	}

	/**
	 * @return The year of release, or an empty string if the name could not be parsed.
	 */
	public String getYear()
	{
		return year ;
	}

	/**
	 * @return true if the edition is known.
	 */
	public boolean hasEditionInfo()
	{
		return hasEditionInfo;
	}

	/**
	 * @return true if the IMDB id is known.
	 */
	public boolean hasImdbInfo()
	{
		return hasImdbInfo;
	}

	/**
	 * @param testDirectory The folder to check.
	 * @return true if it contains at least one folder.
	 */
	public boolean hasSubDirectories( final File testDirectory )
	{
		Preconditions.checkArgument( testDirectory != null ) ;

		return testDirectory.isDirectory() && (testDirectory.listFiles( File::isDirectory ).length > 0) ;
	}

	/**
	 * @return true if The Movie Database id is known.
	 */
	public boolean hasTmdbInfo()
	{
		return hasTmdbInfo;
	}

	/**
	 * @return true if The TV Database id is known.
	 */
	public boolean hasTvdbInfo()
	{
		return hasTvdbInfo;
	}

	/**
	 * @return true if the folder appears to be a movie.
	 */
	public boolean isMovie()
	{
		return isMovie ;
	}

	/**
	 * @return true if the folder appears to be a tv show.
	 */
	public boolean isTVShow()
	{
		return isTVShow ;
	}

	/**
	 * Call setHasEditionInfo( true ) as well, or getDirectoryName() will leave it out. The same applies to the other ids.
	 * @param editionInfo The edition; must not be null.
	 */
	public void setEditionInfo( final String editionInfo )
	{
		Preconditions.checkArgument( editionInfo != null ) ;

		this.editionInfo = editionInfo;
	}

	/**
	 * @param hasEditionInfo true to include the edition in getDirectoryName().
	 */
	public void setHasEditionInfo( boolean hasEditionInfo )
	{
		this.hasEditionInfo = hasEditionInfo;
	}

	/**
	 * @param hasImdbInfo true to include the IMDB id in getDirectoryName().
	 */
	public void setHasImdbInfo( boolean hasImdbInfo )
	{
		this.hasImdbInfo = hasImdbInfo;
	}

	/**
	 * @param hasTmdbInfo true to include The Movie Database id in getDirectoryName().
	 */
	public void setHasTmdbInfo( boolean hasTmdbInfo )
	{
		this.hasTmdbInfo = hasTmdbInfo;
	}

	/**
	 * @param hasTvdbInfo true to include The TV Database id in getDirectoryName().
	 */
	public void setHasTvdbInfo( boolean hasTvdbInfo )
	{
		this.hasTvdbInfo = hasTvdbInfo;
	}

	/**
	 * @param isMovie true if the folder is a movie.
	 */
	public void setMovie( final boolean isMovie )
	{
		this.isMovie = isMovie ;
	}

	/**
	 * @param showOrMovieName The name without the year or tags; must not be null.
	 */
	public void setShowOrMovieName( final String showOrMovieName )
	{
		Preconditions.checkArgument( showOrMovieName != null ) ;

		this.showOrMovieName = showOrMovieName;
	}

	/**
	 * @param imdbInfo The IMDB id; must not be null.
	 */
	public void setImdbInfo( final String imdbInfo )
	{
		Preconditions.checkArgument( imdbInfo != null ) ;

		this.imdbInfo = imdbInfo;
	}

	/**
	 * @param tmdbInfo The Movie Database id; must not be null.
	 */
	public void setTmdbInfo( final String tmdbInfo )
	{
		Preconditions.checkArgument( tmdbInfo != null ) ;

		this.tmdbInfo = tmdbInfo;
	}

	/**
	 * @param tvdbInfo The TV Database id; must not be null.
	 */
	public void setTvdbInfo( final String tvdbInfo )
	{
		Preconditions.checkArgument( tvdbInfo != null ) ;

		this.tvdbInfo = tvdbInfo;
	}

	/**
	 * @param isTVShow true if the folder is a tv show.
	 */
	public void setTVShow( final boolean isTVShow )
	{
		this.isTVShow = isTVShow ;
	}

	/**
	 * @param year The year of release; must not be null.
	 */
	public void setYear( final String year )
	{
		Preconditions.checkArgument( year != null ) ;

		this.year = year ;
	}

	/**
	 * @return The parsed parts as formatted JSON.
	 */
	@Override
	public String toString()
	{
		GsonBuilder builder = new GsonBuilder() ; 
		builder.setPrettyPrinting() ; 
		Gson gson = builder.create() ;
		String json = gson.toJson( this ) ;
		return json ;
	}
}
