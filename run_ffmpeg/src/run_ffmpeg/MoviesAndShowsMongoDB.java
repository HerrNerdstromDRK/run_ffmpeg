package run_ffmpeg;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;

import run_ffmpeg.ffmpeg.FFmpeg_ProbeResult;

import org.bson.codecs.configuration.CodecProvider;
import org.bson.codecs.configuration.CodecRegistry;
import org.bson.codecs.pojo.PojoCodecProvider;
import org.bson.conversions.Bson;

import static com.mongodb.MongoClientSettings.getDefaultCodecRegistry;
import static org.bson.codecs.configuration.CodecRegistries.fromProviders;
import static org.bson.codecs.configuration.CodecRegistries.fromRegistries;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

import com.mongodb.MongoClientSettings;
import com.mongodb.MongoCredential;
import com.mongodb.ServerAddress;  

/**
 * Connects to the MoviesAndShows database and provides its collections.
 * This class provides basic login and interaction services, plus some larger
 *  database functions, but generally does not manage the data in the database.
 *
 * <p>Supported workflows, by collection. The "action_" collections are job queues: a loader or stage inserts jobs, and
 *  the consuming stage removes each one as it takes it.</p>
 * <pre>
 * Subtitles      action_extractsubtitle           videos to extract (Subtitles_LoadDatabase -> ExtractSubtitle)
 *                action_createsrtswithocr         .sup files to OCR (ExtractSubtitle -> SubtitleOCR)
 * Transcription  action_createsrtswithtranscribe  video files to transcribe
 * Movie choice   action_makemoviechoice           movies awaiting a user's choice (UpdateNamesWithTMDB -> web app)
 *                action_mademoviechoice           movies to rename (web app/UpdateNamesWithTMDB -> MadeMovieChoice)
 * Upgrade        action_transcodemkvfiles         videos to transcode (UpgradeMKV_LoadDatabase -> UpgradeMKV_TranscodeFiles)
 * Data           probeinfo                        ffprobe results, maintained by ProbeDirectories
 *                hdmoviesandshows, sdmoviesandshows
 * </pre>
 *
 * <p>Each instance opens its own connection, so share one instance within a program. The connection may be used by
 *  several threads at the same time.</p>
 * @author Dan
 */
public class MoviesAndShowsMongoDB
{
	/// Setup the logging subsystem
	private transient Logger log = null ;
	//	private transient Common common = null ;

	/// The connection to the server. Kept for the life of this object and never explicitly closed.
	private com.mongodb.client.MongoClient persistentMongoClient = null ;
	/// The MoviesAndShows database, configured to convert documents to and from Java objects.
	private MongoDatabase persistentDatabaseHandle = null ;
	/// The address of the database server on the local network.
	private final String mongoDBHostName = "192.168.1.132" ;
	/// The port of the database server; 27017 is MongoDB's default.
	private final int mongoDBPortNumber = 27017 ;
	/// The name of the database that holds every collection below.
	private final String databaseName = "MoviesAndShows" ;
	/// Results of ffprobe, one document per video file.
	private final String probeInfoCollectionName = "probeinfo" ;
	/// High definition files.
	private final String hDMoviesAndShowsCollectionName = "hdmoviesandshows" ;
	/// Standard definition files.
	private final String sDMoviesAndShowsCollectionName = "sdmoviesandshows" ;
	/// Movies awaiting a user's choice. The movie_choice web app uses the same name, so change both together.
	private final String action_MakeMovieChoiceName = "action_makemoviechoice" ;
	/// Queue of movies to rename. The movie_choice web app uses the same name, so change both together.
	private final String action_MadeMovieChoiceName = "action_mademoviechoice" ;
	/// Queue of videos to transcode.
	private final String action_TranscodeMKVFilesInfoCollectionName = "action_transcodemkvfiles" ;
	/// Queue of video files to transcribe.
	private final String action_CreateSRTsWithTranscribe = "action_createsrtswithtranscribe" ;
	/// Queue of .sup files that need OCR.
	private final String action_CreateSRTsWithOCR = "action_createsrtswithocr" ;
	/// Queue of videos whose subtitles need to be extracted.
	private final String action_ExtractSubtitle = "action_extractsubtitle" ;

	/// File name to which to log activities for this application.
	static private final String logFileName = "log_movies_and_shows_mongodb.txt" ;


	/**
	 * Create a new instance of this class.
	 * Setup basic configuration options and login to the database.
	 */
	public MoviesAndShowsMongoDB()
	{
		log = Common.setupLogger( logFileName, this.getClass().getName() ) ;
		init() ;
	}

	/**
	 * Same as the default constructor, but shares the caller's logger.
	 * @param log Logger to share.
	 */
	public MoviesAndShowsMongoDB( Logger log )
	{
		this.log = log ;
		init() ;
	}

	/**
	 * Silence the database driver's own logging, then connect.
	 */
	private void init()
	{
		java.util.logging.Logger.getLogger( "org.mongodb.driver" ).setLevel( Level.SEVERE );
		java.util.logging.Logger.getLogger( "JULLogger" ).setLevel(Level.OFF );
		//		common = new Common( log ) ;
		loginAndConfigureDatabase() ;
	}

	/**
	 * Return a handle to the logged in database.
	 * If not already logged in, do so now.
	 * @return The database handle.
	 */
	public MongoDatabase getDatabase()
	{
		if( null == persistentDatabaseHandle )
		{
			loginAndConfigureDatabase() ;
		}
		return persistentDatabaseHandle ;
	}

	/**
	 * Connect to the database and store its handle. Does nothing if already connected.
	 * The driver connects in the background, so an unreachable server is only reported when a collection is first used.
	 */
	private void loginAndConfigureDatabase()
	{
		if( persistentDatabaseHandle != null )
		{
			// Already configured.
			return ;
		}
		// Creating a MongoClient and connect to the database server 
		//	      MongoClient mongo = new MongoClient( "inventory.t43ck.mongodb.net" , 8888 );
		ServerAddress serverAddress = new ServerAddress( mongoDBHostName, mongoDBPortNumber ) ;
		MongoClientSettings settings = MongoClientSettings.builder()
				.applyToClusterSettings( builder ->
				builder.hosts( Arrays.asList( serverAddress ) ) )
				.build() ;
		persistentMongoClient = MongoClients.create( settings ) ;

		// Setup the providers for passing Plain Old Java Objects (POJOs) to and from the database
		// Classes stored this way need a public default constructor and public fields or getters and setters.
		CodecProvider pojoCodecProvider = PojoCodecProvider.builder().automatic( true ).build() ;
		CodecRegistry pojoCodecRegistry = fromRegistries( getDefaultCodecRegistry(), fromProviders(pojoCodecProvider) ) ;

		// Login to the database
		//		MongoCredential credential = 
		// NOTE: this credential is created and then discarded, so the connection is made without a login.
		MongoCredential.createCredential("dan", "MoviesAndShows", "BqQyH2r5xJuNu2A".toCharArray()); 
		log.fine( "Connected to the database successfully" );  

		// Configure the database to use the POJO provider and retrieve the handle
		persistentDatabaseHandle = persistentMongoClient.getDatabase( databaseName ).withCodecRegistry( pojoCodecRegistry ) ;
	}

	/**
	 * @return The collection of high definition files.
	 */
	public MongoCollection< HDorSDFile > getHDMoviesAndShowsCollection()
	{
//		log.fine( "Getting HDMoviesAndShowsCollection" )  ;
		MongoCollection< HDorSDFile > theCollection = persistentDatabaseHandle.getCollection( hDMoviesAndShowsCollectionName,
				HDorSDFile.class ) ;
		return theCollection ;
	}

	/**
	 * Permanently delete the collection of high definition files.
	 */
	public void dropHDMoviesAndShowCollection()
	{
		log.info( "Dropping HDMoviesAndShowsCollection" )  ;
		getHDMoviesAndShowsCollection().drop() ;
	}

	/**
	 * @return The collection of standard definition files.
	 */
	public MongoCollection< HDorSDFile > getSDMoviesAndShowsCollection()
	{
//		log.fine( "Getting SDMoviesAndShowsCollection" )  ;
		MongoCollection< HDorSDFile > theCollection = persistentDatabaseHandle.getCollection( sDMoviesAndShowsCollectionName,
				HDorSDFile.class ) ;
		return theCollection ;
	}

	/**
	 * Permanently delete the collection of standard definition files.
	 */
	public void dropSDMoviesAndShowCollection()
	{
		log.info( "Dropping SDMoviesAndShowsCollection" )  ;
		getSDMoviesAndShowsCollection().drop() ;
	}

	/**
	 * @return The collection of ffprobe results, one document per video file.
	 */
	public MongoCollection< FFmpeg_ProbeResult > getProbeInfoCollection()
	{	
//		log.fine( "Getting probeInfoCollection" )  ;
		MongoCollection< FFmpeg_ProbeResult > theCollection = persistentDatabaseHandle.getCollection( probeInfoCollectionName,
				FFmpeg_ProbeResult.class ) ;
		return theCollection ;
	}

	/**
	 * Permanently delete all ffprobe results. ProbeDirectories would have to examine every file again.
	 */
	public void dropProbeInfoCollection()
	{
		log.info( "Dropping probeInfoCollection" )  ;
		getProbeInfoCollection().drop() ;
	}
	
	/**
	 * Read every ffprobe result into memory. See also loadProbeInfoMap(), which returns the same data by path.
	 * @return A non-null list, although it may be empty.
	 */
	public List< FFmpeg_ProbeResult > getAllProbeInfoInstances()
	{
		List< FFmpeg_ProbeResult > allProbeInfoInstances = new ArrayList< FFmpeg_ProbeResult >() ;
		
		// ".*" matches every document.
		Bson findFilesFilter = Filters.regex( "fileNameWithPath", ".*" ) ;
		FindIterable< FFmpeg_ProbeResult > probeInfoFindResult = getProbeInfoCollection().find( findFilesFilter ) ;

		Iterator< FFmpeg_ProbeResult > probeInfoFindResultIterator = probeInfoFindResult.iterator() ;

		// This loop stores all FFmpegProbeResults in a single structure
		while( probeInfoFindResultIterator.hasNext() )
		{
			FFmpeg_ProbeResult probeResult = probeInfoFindResultIterator.next() ;
			allProbeInfoInstances.add( probeResult ) ;
		}
		return allProbeInfoInstances ;
	}

	/**
	 * @return The queue of videos to transcode.
	 */
	public MongoCollection< FFmpeg_ProbeResult > getAction_TranscodeMKVFileInfoCollection()
	{	
		log.fine( "Getting action_TranscodeMKVFilesInfoCollectionName" ) ;
		MongoCollection< FFmpeg_ProbeResult > theCollection = persistentDatabaseHandle.getCollection(
				action_TranscodeMKVFilesInfoCollectionName,
				FFmpeg_ProbeResult.class ) ;
		return theCollection ;
	}

	/**
	 * Permanently delete every job waiting to be transcoded.
	 */
	public void dropAction_TranscodeMKVFileInfoCollection()
	{
		log.info( "Dropping action_TranscodeMKVFilesInfoCollectionName" )  ;
		getAction_TranscodeMKVFileInfoCollection().drop() ;
	}
	
	/**
	 * @return The queue of video files to transcribe.
	 */
	public MongoCollection< JobRecord_FileNameWithPath > getAction_CreateSRTsWithTranscribeCollection()
	{	
		log.fine( "Getting action_CreateSRTsWithTranscribe" ) ;
		MongoCollection< JobRecord_FileNameWithPath > theCollection = persistentDatabaseHandle.getCollection(
				action_CreateSRTsWithTranscribe,
				JobRecord_FileNameWithPath.class ) ;
		return theCollection ;
	}

	/**
	 * Permanently delete every job waiting to be transcribed.
	 */
	public void dropAction_CreateSRTsWithTranscribeCollection()
	{
		log.info( "Dropping action_CreateSRTsWithAI" )  ;
		getAction_CreateSRTsWithTranscribeCollection().drop() ;
	}
	
	/**
	 * NOTE: the log message in this method names the OCR queue by mistake; the collection returned is the correct one.
	 * @return The queue of videos whose subtitles need to be extracted.
	 */
	public MongoCollection< JobRecord_FileNameWithPath > getAction_ExtractSubtitleCollection()
	{	
		log.fine( "Getting action_CreateSRTsWithOCR" ) ;
		MongoCollection< JobRecord_FileNameWithPath > theCollection = persistentDatabaseHandle.getCollection(
				action_ExtractSubtitle,
				JobRecord_FileNameWithPath.class ) ;
		return theCollection ;
	}

	/**
	 * Permanently delete every job waiting to be extracted.
	 */
	public void dropAction_ExtractSubtitleCollection()
	{
		log.info( "Dropping action_ExtractSubtitleCollection" )  ;
		getAction_ExtractSubtitleCollection().drop() ;
	}
	
	/**
	 * @return The queue of .sup files that need OCR. Never add any other type of file.
	 */
	public MongoCollection< JobRecord_FileNameWithPath > getAction_CreateSRTsWithOCRCollection()
	{	
		log.fine( "Getting action_CreateSRTsWithOCR" ) ;
		MongoCollection< JobRecord_FileNameWithPath > theCollection = persistentDatabaseHandle.getCollection(
				action_CreateSRTsWithOCR,
				JobRecord_FileNameWithPath.class ) ;
		return theCollection ;
	}

	/**
	 * Permanently delete every job waiting for OCR. The .sup files themselves are not affected.
	 */
	public void dropAction_CreateSRTsWithOCRCollection()
	{
		log.info( "Dropping action_CreateSRTsWithOCR" )  ;
		getAction_CreateSRTsWithOCRCollection().drop() ;
	}
	
	/**
	 * Permanently delete every movie waiting for the user's choice.
	 */
	public void dropAction_MakeMovieChoiceColletion()
	{
		log.info( "Dropping action_MakeMovieChoiceColletion" )  ;
		getAction_MakeMovieChoiceCollection().drop() ;
	}
	
	/**
	 * @return The movies waiting for the user to choose between possible matches in the movie_choice web app.
	 */
	public MongoCollection< JobRecord_MakeMovieChoice > getAction_MakeMovieChoiceCollection()
	{	
		log.fine( "Getting action_MakeMovieChoice" ) ;
		MongoCollection< JobRecord_MakeMovieChoice > theCollection = persistentDatabaseHandle.getCollection(
				action_MakeMovieChoiceName,
				JobRecord_MakeMovieChoice.class ) ;
		return theCollection ;
	}
	
	/**
	 * Permanently delete every movie waiting to be renamed.
	 */
	public void dropAction_MadeMovieChoiceColletion()
	{
		log.info( "Dropping action_MadeMovieChoiceColletion" )  ;
		getAction_MadeMovieChoiceCollection().drop() ;
	}
	
	/**
	 * @return The queue of movies whose match is decided and are ready to be renamed.
	 */
	public MongoCollection< JobRecord_MadeMovieChoice > getAction_MadeMovieChoiceCollection()
	{	
		log.fine( "Getting action_MadeMovieChoice" ) ;
		MongoCollection< JobRecord_MadeMovieChoice > theCollection = persistentDatabaseHandle.getCollection(
				action_MadeMovieChoiceName,
				JobRecord_MadeMovieChoice.class ) ;
		return theCollection ;
	}

//	public void dropJobRecord_ProbeFileInfoCollection()
//	{
//		log.info( "Dropping jobRecord_ProbeFileInfoCollection" )  ;
//		getJobRecord_ProbeFileInfoCollection().drop() ;
//	}

//	public MongoCollection< JobRecord_ProbeFile > getJobRecord_ProbeFileInfoCollection()
//	{	
//		log.fine( "Getting jobRecord_ProbeFileInfoCollection" )  ;
//		MongoCollection< JobRecord_ProbeFile > theCollection = persistentDatabaseHandle.getCollection(
//				jobRecord_ProbeFileInfoCollectionName,
//				JobRecord_ProbeFile.class ) ;
//		return theCollection ;
//	}
//
//	public void dropJobRecord_UpdateCorrelatedFileInfoCollectionName()
//	{
//		log.info( "Dropping jobRecord_UpdateCorrelatedFileInfoCollection" )  ;
//		getJobRecord_TranscodeMKVFileInfoCollection().drop() ;
//	}
//
//	public MongoCollection< JobRecord_UpdateCorrelatedFile > getJobRecord_UpdateCorrelatedFileInfoCollectionName()
//	{	
//		log.fine( "Getting jobRecord_UpdateCorrelatedFileInfoCollection" )  ;
//		MongoCollection< JobRecord_UpdateCorrelatedFile > theCollection = persistentDatabaseHandle.getCollection(
//				jobRecord_UpdateCorrelatedFileInfoCollectionName,
//				JobRecord_UpdateCorrelatedFile.class ) ;
//		return theCollection ;
//	}

	/**
	 * Read all FFmpegProbeResults from the database and return them in a map keyed by the long path to the document.
	 * @return A non-null map, although it may be empty.
	 */
	public Map< String, FFmpeg_ProbeResult > loadProbeInfoMap()
	{
		MongoCollection< FFmpeg_ProbeResult > probeInfoCollection = getProbeInfoCollection() ;
		Map< String, FFmpeg_ProbeResult > probeInfoMap = new HashMap< String, FFmpeg_ProbeResult >() ;

		log.fine( "Running probeInfo find..." ) ;

		// First, let's pull the info from the probeInfoCollection
		Bson findFilesFilter = Filters.regex( "fileNameWithPath", ".*" ) ;
		FindIterable< FFmpeg_ProbeResult > probeInfoFindResult = probeInfoCollection.find( findFilesFilter ) ;

		Iterator< FFmpeg_ProbeResult > probeInfoFindResultIterator = probeInfoFindResult.iterator() ;

		while( probeInfoFindResultIterator.hasNext() )
		{
			FFmpeg_ProbeResult probeResult = probeInfoFindResultIterator.next() ;
			final String pathToFile = probeResult.getFileNameWithPath() ;

			// Store the FFmpegProbeResult
			probeInfoMap.put( pathToFile, probeResult ) ;
		} // while( hasNext() )

		log.fine( "Read " + probeInfoMap.size() + " probeInfo document(s)" ) ;
		return probeInfoMap ;
	}	
}
