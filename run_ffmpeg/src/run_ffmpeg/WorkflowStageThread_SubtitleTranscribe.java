package run_ffmpeg;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.logging.Logger;

import org.apache.commons.io.FilenameUtils;

import com.mongodb.client.MongoCollection;

import run_ffmpeg.ffmpeg.FFmpeg_ProbeResult;
import run_ffmpeg.ffmpeg.FFmpeg_Stream;

/**
 * Transcribe stage: creates an English .srt file for a video that has no usable subtitles, using speech recognition.
 *
 * <p>Supported workflow: transcription (only stage).</p>
 * <pre>
 * Input queue:  action_createsrtswithtranscribe (video files, filled by WorkflowStageThread_ExtractSubtitle and
 *               CreateSRTsWithAI_LoadDatabase)
 * Output queue: none
 * </pre>
 *
 * <p>The video is only ever read; this stage never deletes, moves or changes it. The audio is extracted to a private
 *  temporary folder, and only the files that this stage created there are deleted.</p>
 *
 * <p>Speech recognition needs most of the graphics card's memory, as does llama-server, so WorkflowOrchestrator runs this
 *  stage only after the OCR stage has finished and llama-server has stopped.</p>
 */
public class WorkflowStageThread_SubtitleTranscribe extends WorkflowStageThread
{
	/// The queue of video files waiting to be transcribed.
	protected transient MongoCollection< JobRecord_FileNameWithPath > createSRTWithTranscribeCollection = null ;
	/// Runs the speech recognition program.
	protected transient WhisperCPP whisper = null ;

	/**
	 * @param threadName Name to use in log messages.
	 * @param log Logger to share.
	 * @param common Shared helper object.
	 * @param masMDB Shared database connection.
	 */
	public WorkflowStageThread_SubtitleTranscribe( final String threadName, Logger log, Common common, MoviesAndShowsMongoDB masMDB )
	{
		super( threadName, log, common, masMDB ) ;
		createSRTWithTranscribeCollection = masMDB.getAction_CreateSRTsWithTranscribeCollection() ;
		whisper = new WhisperCPP( log, common ) ;
	}

	/**
	 * Take one video from the queue and transcribe it.
	 * @return true if a job was taken, even if it was invalid or failed; false if the queue was empty.
	 */
	@Override
	public boolean doAction()
	{
		final JobRecord_FileNameWithPath jobRecord = createSRTWithTranscribeCollection.findOneAndDelete( null ) ;
		if( null == jobRecord )
		{
			return false ;
		}

		setWorkInProgress( true ) ;
		try
		{
			transcribeVideoFile( new File( jobRecord.getFileNameWithPath() ) ) ;
		}
		finally
		{
			setWorkInProgress( false ) ;
		}
		return true ;
	}

	/**
	 * Create "name.en.srt" beside a video by transcribing its audio. An existing .srt file is never replaced.
	 * If the video has no speech, an "Empty" .srt marker is written so that the file is not considered again.
	 * Failures are logged and leave nothing behind, so the loader will queue the video again on its next run.
	 * @param videoFile The video file. Never modified, moved or deleted.
	 * @return true if the .srt file (or the marker) was created.
	 */
	public boolean transcribeVideoFile( final File videoFile )
	{
		assert( videoFile != null ) ;

		// Also catches .wav jobs left in the queue by earlier versions of this program.
		if( !FilenameUtils.isExtension( videoFile.getName(), Common.getVideoExtensions() ) )
		{
			log.warning( getName() + " Ignoring transcribe job that is not a video file: " + videoFile.getAbsolutePath() ) ;
			return false ;
		}
		if( !videoFile.exists() )
		{
			log.warning( getName() + " Unable to find video file: " + videoFile.getAbsolutePath() ) ;
			return false ;
		}

		final File srtFile = new File( videoFile.getParentFile(), FilenameUtils.getBaseName( videoFile.getName() ) + ".en.srt" ) ;
		if( srtFile.exists() )
		{
			// The same video may have been queued twice.
			log.info( getName() + " Skipping file that already has subtitles: " + videoFile.getAbsolutePath() ) ;
			return false ;
		}

		final FFmpeg_ProbeResult probeResult = common.ffprobeFile( videoFile, log ) ;
		final FFmpeg_Stream audioStream = (null == probeResult) ? null : chooseAudioStream( probeResult ) ;
		if( null == audioStream )
		{
			log.warning( getName() + " Unable to find an audio stream in: " + videoFile.getAbsolutePath() ) ;
			return false ;
		}

		log.info( getName() + " Transcribing audio stream " + audioStream.index + " of " + videoFile.getAbsolutePath() ) ;
		if( common.getTestMode() )
		{
			return false ;
		}

		File workFolder = null ;
		File wavFile = null ;
		File temporarySRTFile = null ;
		try
		{
			// Work in a private folder on the local disk: a partial result can never appear beside the video, and the plain
			// file name avoids trouble with special characters in movie names.
			workFolder = Files.createTempDirectory( "run_ffmpeg_transcribe_" ).toFile() ;
			wavFile = new File( workFolder, "audio.wav" ) ;
			temporarySRTFile = new File( workFolder, "audio.srt" ) ;

			if( !common.extractAudioStreamFromAVFile( videoFile, wavFile, audioStream.index ) )
			{
				log.warning( getName() + " Unable to extract the audio from " + videoFile.getAbsolutePath() ) ;
				return false ;
			}
			if( null == whisper.transcribeToSRT( wavFile, isEnglish( audioStream ) ) )
			{
				return false ;
			}

			if( Files.readString( temporarySRTFile.toPath() ).isBlank() )
			{
				log.info( getName() + " No speech found; creating empty srt file for " + videoFile.getAbsolutePath() ) ;
				(new SRTFileUtils( log, common )).writeEmptySRTFile( srtFile ) ;
			}
			else
			{
				Common.moveWithoutOverwrite( temporarySRTFile.toPath(), srtFile.toPath() ) ;
				log.info( getName() + " Created " + srtFile.getAbsolutePath() ) ;
			}
			return true ;
		}
		catch( IOException theException )
		{
			log.warning( getName() + " Unable to transcribe " + videoFile.getAbsolutePath() + ": " + theException.toString() ) ;
			return false ;
		}
		finally
		{
			// Delete only what was created above. delete() on a folder fails harmlessly if anything else is in it.
			if( wavFile != null ) wavFile.delete() ;
			if( temporarySRTFile != null ) temporarySRTFile.delete() ;
			if( workFolder != null ) workFolder.delete() ;
		}
	}

	/**
	 * Choose which audio stream to transcribe: the first English one, or else the first one. Commentary is used only if
	 *  there is nothing else, because an English commentary on a foreign movie is not its dialogue.
	 * @param probeResult Describes the video and its streams.
	 * @return The stream, or null if the video has no audio.
	 */
	protected static FFmpeg_Stream chooseAudioStream( final FFmpeg_ProbeResult probeResult )
	{
		final List< FFmpeg_Stream > audioStreams = probeResult.getStreamsByCodecType( "audio" ) ;

		FFmpeg_Stream firstMainStream = null ;
		for( FFmpeg_Stream audioStream : audioStreams )
		{
			if( isCommentary( audioStream ) )
			{
				continue ;
			}
			if( isEnglish( audioStream ) )
			{
				return audioStream ;
			}
			if( null == firstMainStream )
			{
				firstMainStream = audioStream ;
			}
		}
		if( firstMainStream != null )
		{
			return firstMainStream ;
		}
		return audioStreams.isEmpty() ? null : audioStreams.get( 0 ) ;
	}

	/**
	 * @param audioStream An audio stream.
	 * @return true if the stream is marked as, or titled, a commentary.
	 */
	protected static boolean isCommentary( final FFmpeg_Stream audioStream )
	{
		if( (audioStream.disposition != null) && (audioStream.disposition.comment != 0) )
		{
			return true ;
		}
		final String title = (null == audioStream.tags) ? null : audioStream.tags.get( "title" ) ;
		return (title != null) && title.toLowerCase().contains( "commentary" ) ;
	}

	/**
	 * @param audioStream An audio stream.
	 * @return true if the stream is tagged as English; false for any other language or if it has no language tag.
	 */
	protected static boolean isEnglish( final FFmpeg_Stream audioStream )
	{
		final String language = (null == audioStream.tags) ? null : audioStream.tags.get( "language" ) ;
		return WorkflowStageThread_ExtractSubtitle.isAllowableSubTitleLanguage( language ) ;
	}

	/**
	 * @return The number of videos waiting to be transcribed.
	 */
	@Override
	public String getUpdateString()
	{
		return "Database size: " + createSRTWithTranscribeCollection.countDocuments() ;
	}
}
