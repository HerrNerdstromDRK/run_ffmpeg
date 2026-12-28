package run_ffmpeg;

import java.io.File;

import com.google.gson.Gson;

/**
 * A job that consists of a single file to process. Stored as one document in a MongoDB queue.
 *
 * <p>Supported workflows: subtitles and transcription. The queue that holds the job determines what is done with it:</p>
 * <ul>
 * <li>action_extractsubtitle: a video file.</li>
 * <li>action_createsrtswithocr: a .sup file.</li>
 * <li>action_createsrtswithtranscribe: a video file.</li>
 * </ul>
 */
public class JobRecord_FileNameWithPath
{
	/// Full path to the file. The extract stage searches the database by this field name, so do not rename it.
	public String fileNameWithPath = null ;
	
	/**
	 * Default public constructor mandatory for serialization.
	 */
	public JobRecord_FileNameWithPath()
	{}
	
	/**
	 * @param fileNameWithPath Full path to the file.
	 */
	public JobRecord_FileNameWithPath( final String fileNameWithPath )
	{
		this.fileNameWithPath = fileNameWithPath ;
	}
	
	/**
	 * @param inputFile The file; its absolute path is stored.
	 */
	public JobRecord_FileNameWithPath( final File inputFile )
	{
		this.fileNameWithPath = inputFile.getAbsolutePath() ;
	}

	/**
	 * @return Full path to the file.
	 */
	public String getFileNameWithPath()
	{
		return fileNameWithPath ;
	}

	/**
	 * @param fileNameWithPath Full path to the file.
	 */
	public void setFileNameWithPath( final String fileNameWithPath )
	{
		this.fileNameWithPath = fileNameWithPath ;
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
