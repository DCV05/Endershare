package app;

import static app.Texts.tr;

import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.NoSuchFileException;
import java.util.Locale;

/**
 * Por qué no ha salido algo, dicho para quien lo lee: qué pasa y qué hace falta.
 *
 * <p>Los fallos llegan de Git, de Java o del sistema, cada uno con su frase
 * («https://github.com/…: 408 Request Timeout»). Aquí se reducen a los pocos que
 * cambian lo que la persona tiene que hacer; el texto original va al registro y
 * al informe, nunca a la pantalla.</p>
 */
public enum Failure
{

	NO_NETWORK( true ), GITHUB_DOWN( true ), MINECRAFT_SILENT( true ), FILE_IN_USE( true ), UNKNOWN( true ),
	SESSION_EXPIRED( false ), NO_ACCESS( false ), DISK_FULL( false ), OUT_OF_MEMORY( false ), DOES_NOT_FIT( false );

	private final boolean passes;

	Failure( boolean passes )
	{
		this.passes = passes;
	}

	/** Se arregla solo con volver a intentarlo; los demás esperan a una persona. */
	public boolean passes()
	{
		return passes;
	}

	public String what()
	{
		return switch( this )
		{
			case NO_NETWORK -> tr( "there is no connection to GitHub" );
			case GITHUB_DOWN -> tr( "GitHub is not answering" );
			case MINECRAFT_SILENT -> tr( "Minecraft has not confirmed that it saved" );
			case FILE_IN_USE -> tr( "another program is using the world files" );
			case SESSION_EXPIRED -> tr( "the GitHub session has expired" );
			case NO_ACCESS -> tr( "this account cannot write in this world" );
			case DISK_FULL -> tr( "this computer has run out of space" );
			case OUT_OF_MEMORY -> tr( "Endershare has run out of memory" );
			case DOES_NOT_FIT -> tr( "GitHub does not take this world as it is" );
			case UNKNOWN -> tr( "the copy did not finish" );
		};
	}

	/** Lo que tiene que hacer la persona, o vacío si no hace falta nada. */
	public String todo()
	{
		return switch( this )
		{
			case FILE_IN_USE -> tr( "Close GitHub Desktop or any program looking at the folder." );
			case SESSION_EXPIRED -> tr( "Sign in again." );
			case NO_ACCESS -> tr( "Ask its owner to invite you again." );
			case DISK_FULL -> tr( "Free some space and try again." );
			case OUT_OF_MEMORY -> tr( "Close Endershare when you finish playing and open it again." );
			case DOES_NOT_FIT -> tr( "Take out what is too big and try again." );
			default -> "";
		};
	}

	/**
	 * Clasifica por la causa más honda que se reconozca: JGit y Java envuelven el
	 * motivo real en dos o tres capas de «no se pudo».
	 */
	public static Failure of( Throwable failure )
	{
		Failure result = UNKNOWN;
		int depth = 0;
		for( Throwable cause = failure; cause != null && depth < 12; cause = cause.getCause(), depth++ )
		{
			Failure recognised = recognise( cause );
			if( recognised != UNKNOWN )
				result = recognised;
		}
		return result;
	}

	private static Failure recognise( Throwable cause )
	{
		// Sin la dirección: un repositorio que se llame «pepe401» no es una sesión caducada
		String message = String.valueOf( cause.getMessage() ).replaceAll( "https?://\\S+", "" ).toLowerCase( Locale.ROOT );
		Failure result = UNKNOWN;
		if( cause instanceof OutOfMemoryError )
			result = OUT_OF_MEMORY;
		else if( mentions( message, "no space left", "not enough space", "espacio en disco", "disk full" ) )
			result = DISK_FULL;
		else if( answers( message, "401" ) || mentions( message, "not authorized", "bad credentials", "authentication is required" ) )
			result = SESSION_EXPIRED;
		else if( answers( message, "403" ) || mentions( message, "permission to", "not permitted", "git-receive-pack not found", "repository not found" ) )
			result = NO_ACCESS;
		else if( answers( message, "408", "429", "500", "502", "503", "504" ) || mentions( message, "timed out", "timeout" ) || cause instanceof SocketTimeoutException )
			result = GITHUB_DOWN;
		else if( cause instanceof UnknownHostException || cause instanceof ConnectException || cause instanceof NoRouteToHostException
				|| cause instanceof SocketException || cause instanceof javax.net.ssl.SSLException
				|| cause instanceof java.nio.channels.UnresolvedAddressException )
			result = NO_NETWORK;
		// En Windows un fichero abierto por otro no se puede leer ni cambiar
		else if( cause instanceof AccessDeniedException || cause instanceof FileSystemException && !(cause instanceof NoSuchFileException)
				|| cause instanceof IOException && mentions( message, "used by another process", "locked a portion", "access is denied", "cannot lock",
						"utilizado por otro proceso", "bloqueada una parte", "acceso denegado" ) )
			result = FILE_IN_USE;
		return result;
	}

	/** Un código de respuesta suelto, y no tres cifras dentro del nombre de un fichero o de un commit. */
	private static boolean answers( String message, String... codes )
	{
		return java.util.regex.Pattern.compile( "\\b(" + String.join( "|", codes ) + ")\\b" ).matcher( message ).find();
	}

	private static boolean mentions( String message, String... fragments )
	{
		boolean result = false;
		for( String fragment : fragments )
			result |= message.contains( fragment );
		return result;
	}
}
