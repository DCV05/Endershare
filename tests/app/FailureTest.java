package app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.UnknownHostException;
import java.nio.file.AccessDeniedException;
import java.nio.file.NoSuchFileException;

import org.eclipse.jgit.api.errors.JGitInternalException;
import org.eclipse.jgit.api.errors.TransportException;
import org.eclipse.jgit.errors.LockFailedException;
import org.junit.jupiter.api.Test;

/** Los fallos llegan envueltos por JGit y por Java: se prueba con las frases que dan de verdad. */
class FailureTest
{
	private static final String REPO = "https://github.com/DCV05/farmland_mc.git: ";

	private static Failure push( String message )
	{
		return Failure.of( new TransportException( REPO + message, new org.eclipse.jgit.errors.TransportException( REPO + message ) ) );
	}

	@Test
	void whatGitHubSaysBecomesWhatThePersonHasToDo()
	{
		// La del 30-dic-2026 a las 15:45
		assertEquals( Failure.GITHUB_DOWN, push( "408 Request Timeout" ) );
		assertEquals( Failure.GITHUB_DOWN, push( "502 Bad Gateway" ) );
		assertEquals( Failure.SESSION_EXPIRED, push( "not authorized" ) );
		assertEquals( Failure.NO_ACCESS, push( "git-receive-pack not permitted on 'https://github.com/DCV05/farmland_mc.git/'" ) );
		assertEquals( Failure.NO_NETWORK, Failure.of( new TransportException( REPO + "cannot open git-receive-pack",
				new UnknownHostException( "github.com" ) ) ) );
	}

	@Test
	void whatHappensInThisComputerIsNotBlamedOnGitHub()
	{
		assertEquals( Failure.DISK_FULL, Failure.of( new JGitInternalException( "x", new IOException( "No space left on device" ) ) ) );
		assertEquals( Failure.FILE_IN_USE, Failure.of( new JGitInternalException( "x", new LockFailedException( new java.io.File( "index" ) ) ) ) );
		assertEquals( Failure.FILE_IN_USE, Failure.of( new AccessDeniedException( "E:\\world\\region\\r.0.0.mca" ) ) );
		assertEquals( Failure.OUT_OF_MEMORY, Failure.of( new OutOfMemoryError( "Java heap space" ) ) );
		assertEquals( Failure.UNKNOWN, Failure.of( new NoSuchFileException( "world/level.dat" ) ) );
		assertEquals( Failure.UNKNOWN, Failure.of( new NullPointerException() ) );
	}

	@Test
	void theNameOfTheRepositoryIsNotTheReason()
	{
		String pepe = "https://github.com/pepe401/mundo403.git: 408 Request Timeout";
		assertEquals( Failure.GITHUB_DOWN, Failure.of( new TransportException( pepe ) ) );
		assertEquals( Failure.UNKNOWN, Failure.of( new IOException( "Missing blob aa401b0000000000000000000000000000000000" ) ) );
	}

	@Test
	void windowsSaysItInTwoLanguages()
	{
		for( String text : new String[]{ "r.0.0.mca (Acceso denegado)", "The process cannot access the file because it is being used by another process",
				"El proceso no tiene acceso al archivo porque otro proceso tiene bloqueada una parte del archivo" } )
			assertEquals( Failure.FILE_IN_USE, Failure.of( new java.io.FileNotFoundException( text ) ), text );
		assertEquals( Failure.NO_NETWORK, Failure.of( new javax.net.ssl.SSLHandshakeException( "Remote host terminated the handshake" ) ) );
	}

	@Test
	void onlyWhatFixesItselfIsTriedAgainInSilence()
	{
		assertTrue( Failure.GITHUB_DOWN.passes() && Failure.NO_NETWORK.passes() );
		for( Failure failure : Failure.values() )
		{
			assertFalse( failure.what().isBlank() );
			assertTrue( failure.passes() || !failure.todo().isBlank(), failure + " no dice que hay que hacer" );
		}
	}
}
