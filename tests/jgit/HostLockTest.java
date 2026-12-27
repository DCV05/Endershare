package jgit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HostLockTest
{
	private static final String REPO = "hoster/farmland";
	private static final String ADDRESS = "farm.craft.ply.gg:25565";

	@TempDir
	Path temporaryDirectory;

	private HttpServer server;

	// Estado mutable del GitHub simulado
	private String lockContent = null;
	private String lockSha = null;
	private boolean forcePutConflict = false;
	private int shaCounter = 0;
	// Prueba de vida simulada: si el server del host "contesta"
	private boolean hostAnswers = true;

	@BeforeEach
	void startApi() throws Exception
	{
		System.setProperty( "endershare.dataDirectory", temporaryDirectory.resolve( "data" ).toString() );
		assertTrue( TokenStore.saveUserData( "hoster", "hoster@example.test", "test-token" ) );

		server = HttpServer.create( new InetSocketAddress( "127.0.0.1", 0 ), 0 );
		server.createContext( "/", this::handleRequest );
		server.start();
		System.setProperty( "endershare.githubApiBase", "http://127.0.0.1:" + server.getAddress().getPort() );
		HostLock.setPingerForTests( address -> hostAnswers
				? new app.ServerPing.Result( true, 2, 4, "1.19" )
				: app.ServerPing.Result.unreachable() );
	}

	@AfterEach
	void stopApi()
	{
		if( server != null )
			server.stop( 0 );
		TokenStore.invalidateSession();
		HostLock.clearPublishedDetails();
		HostLock.setPingerForTests( null );
		System.clearProperty( "endershare.dataDirectory" );
		System.clearProperty( "endershare.githubApiBase" );
	}

	private void placeLock( String hostNickname, String address )
	{
		lockContent = HostLock.lockJson( hostNickname, Instant.now(),
				new HostLock.HostDetails( address, -1, -1, "1.19" ), List.of() ).toString();
		lockSha = "sha-" + (++shaCounter);
	}

	@Test
	void acquiresTheLockWhenThereIsNoFileYet()
	{
		HostLock.AcquireResult result = HostLock.acquire( REPO );
		assertTrue( result.acquired(), result.message() );
		assertNotNull( lockContent );
		assertEquals( "hoster", hostInFile() );
	}

	@Test
	void acquiresAFreeWorldKeepingWhoWantsToPlay() throws Exception
	{
		lockContent = HostLock.lockJson( null, null, HostLock.HostDetails.empty(),
				List.of( new HostLock.WantToPlay( "Vikkavv", Instant.now() ) ) ).toString();
		lockSha = "sha-free";
		HostLock.publishDetails( new HostLock.HostDetails( ADDRESS, -1, -1, "1.19" ) );

		HostLock.AcquireResult result = HostLock.acquire( REPO );
		assertTrue( result.acquired(), result.message() );
		JsonNode written = GitUtils.JSON_MAPPER.readTree( lockContent );
		assertEquals( "hoster", written.path( "host" ).asText() );
		assertEquals( ADDRESS, written.path( "address" ).asText() );
		assertEquals( "Vikkavv", written.path( "wants_to_play" ).get( 0 ).path( "nick" ).asText() );
	}

	@Test
	void refusesWhenAnotherHostAnswersThePing()
	{
		placeLock( "OtherHost", ADDRESS );
		HostLock.AcquireResult result = HostLock.acquire( REPO );
		assertFalse( result.acquired() );
		assertTrue( result.blockedByPeer() );
		assertFalse( result.canTakeOver(), "un host que contesta no se releva ni a mano" );
		assertTrue( result.message().contains( "OtherHost" ), result.message() );
		// Ni siquiera pidiendo el relevo a proposito
		assertFalse( HostLock.acquire( REPO, true ).acquired() );
	}

	@Test
	void aSilentHostCanBeTakenOverOnlyOnPurposeUntilTheWindowPasses()
	{
		placeLock( "OtherHost", ADDRESS );
		hostAnswers = false;

		HostLock.AcquireResult refused = HostLock.acquire( REPO );
		assertFalse( refused.acquired() );
		assertTrue( refused.blockedByPeer() );
		assertTrue( refused.canTakeOver() );
		assertTrue( refused.message().contains( "not answering" ), refused.message() );

		HostLock.AcquireResult onPurpose = HostLock.acquire( REPO, true );
		assertTrue( onPurpose.acquired(), onPurpose.message() );
		assertEquals( "hoster", hostInFile() );
	}

	private String hostInFile()
	{
		try
		{
			return GitUtils.JSON_MAPPER.readTree( lockContent ).path( "host" ).asText( null );
		}
		catch( IOException unreadable )
		{
			throw new AssertionError( "fichero de hosting ilegible: " + lockContent, unreadable );
		}
	}

	@Test
	void aSilentHostIsStaleAfterTheWindowAndTakenOverAutomatically()
	{
		placeLock( "OtherHost", ADDRESS );
		hostAnswers = true;
		assertTrue( HostLock.readStatus( REPO ).reachable() );
		hostAnswers = false;
		HostLock.setTakeoverSecondsForTests( 0 );

		HostLock.Status status = HostLock.readStatus( REPO );
		assertTrue( status.locked() && status.stale() && !status.reachable() );

		HostLock.AcquireResult result = HostLock.acquire( REPO );
		assertTrue( result.acquired(), result.message() );
		assertTrue( result.message().contains( "OtherHost" ) );
	}

	/** Quien juega por VPN con el router cerrado: nadie lo alcanza desde fuera, y no por eso esta caido. */
	@Test
	void aHostThatNeverAnsweredIsNotTakenOverWithoutAsking()
	{
		placeLock( "OtherHost", ADDRESS );
		hostAnswers = false;
		HostLock.setTakeoverSecondsForTests( 0 );

		assertFalse( HostLock.readStatus( REPO ).stale() );
		HostLock.AcquireResult refused = HostLock.acquire( REPO );
		assertFalse( refused.acquired() );
		assertTrue( refused.canTakeOver() );
	}

	@Test
	void aHostWithoutAddressIsNeverStaleButCanBeTakenOverOnPurpose()
	{
		placeLock( "OtherHost", null );
		HostLock.setTakeoverSecondsForTests( 0 );

		HostLock.Status status = HostLock.readStatus( REPO );
		assertTrue( status.locked() && !status.stale() && !status.reachable() );
		HostLock.AcquireResult refused = HostLock.acquire( REPO );
		assertFalse( refused.acquired() );
		assertTrue( refused.canTakeOver() );
		assertTrue( HostLock.acquire( REPO, true ).acquired() );
	}

	@Test
	void resumesItsOwnLockAfterACrash()
	{
		placeLock( "hoster", ADDRESS );
		hostAnswers = false;
		HostLock.AcquireResult result = HostLock.acquire( REPO );
		assertTrue( result.acquired(), result.message() );
	}

	@Test
	void reportsTheWinnerWhenThePutRaceIsLost()
	{
		forcePutConflict = true;
		// La relectura tras el conflicto debe encontrar al ganador de la carrera
		placeLock( "RaceWinner", ADDRESS );
		HostLock.AcquireResult result = HostLock.acquire( REPO );
		assertFalse( result.acquired() );
		assertTrue( result.blockedByPeer() );
		assertTrue( result.message().contains( "RaceWinner" ), result.message() );
	}

	@Test
	void livePlayersComeFromThePingNotFromTheFile()
	{
		placeLock( "OtherHost", ADDRESS );
		HostLock.Status status = HostLock.readStatus( REPO );
		assertTrue( status.reachable() );
		assertEquals( 2, status.details().onlinePlayers() );
		assertEquals( 4, status.details().maxPlayers() );
		assertEquals( ADDRESS, status.details().tunnelAddress() );
	}

	@Test
	void releaseKeepsTheFileWithNoHostAndOnlyForItsOwnLock() throws Exception
	{
		placeLock( "hoster", ADDRESS );
		assertTrue( HostLock.release( REPO ) );
		assertTrue( GitUtils.JSON_MAPPER.readTree( lockContent ).path( "host" ).isNull(), lockContent );
		assertFalse( HostLock.readStatus( REPO ).locked() );

		placeLock( "OtherHost", ADDRESS );
		assertFalse( HostLock.release( REPO ) );
		assertTrue( lockContent.contains( "OtherHost" ) );
	}

	@Test
	void wantToPlayIsAppendedWithoutTouchingTheHost() throws Exception
	{
		placeLock( "OtherHost", ADDRESS );
		assertTrue( HostLock.wantToPlay( REPO ) );
		JsonNode written = GitUtils.JSON_MAPPER.readTree( lockContent );
		assertEquals( "OtherHost", written.path( "host" ).asText() );
		assertEquals( ADDRESS, written.path( "address" ).asText() );
		assertEquals( "hoster", written.path( "wants_to_play" ).get( 0 ).path( "nick" ).asText() );

		// Repetirlo sustituye la entrada propia en vez de duplicarla
		assertTrue( HostLock.wantToPlay( REPO ) );
		assertEquals( 1, GitUtils.JSON_MAPPER.readTree( lockContent ).path( "wants_to_play" ).size() );
		assertEquals( 1, HostLock.readStatus( REPO ).wantsToPlay().size() );
	}

	@Test
	void failsClosedWhenGitHubIsUnreachable()
	{
		System.setProperty( "endershare.githubApiBase", "http://127.0.0.1:1" );
		HostLock.AcquireResult result = HostLock.acquire( REPO );
		assertFalse( result.acquired() );
		assertFalse( result.blockedByPeer() );
	}

	private void handleRequest( HttpExchange exchange ) throws IOException
	{
		String path = exchange.getRequestURI().getPath();
		String method = exchange.getRequestMethod();
		try
		{
			if( path.equals( "/repos/" + REPO + "/contents/" + HostLock.LOCK_FILE_PATH ) )
			{
				handleContents( exchange, method );
				return;
			}
			respond( exchange, 404, "{\"message\":\"unexpected " + method + " " + path + "\"}" );
		}
		finally
		{
			exchange.close();
		}
	}

	private void handleContents( HttpExchange exchange, String method ) throws IOException
	{
		if( method.equals( "GET" ) )
		{
			if( lockContent == null )
			{
				respond( exchange, 404, "{\"message\":\"Not Found\"}" );
				return;
			}
			String encoded = Base64.getEncoder().encodeToString( lockContent.getBytes( StandardCharsets.UTF_8 ) );
			respond( exchange, 200, "{\"sha\":\"" + lockSha + "\",\"content\":\"" + encoded + "\"}" );
			return;
		}
		JsonNode body = GitUtils.JSON_MAPPER.readTree( new String( exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8 ) );
		String expectedSha = body.path( "sha" ).asText( null );
		if( method.equals( "PUT" ) )
		{
			if( forcePutConflict )
			{
				respond( exchange, 409, "{\"message\":\"conflict\"}" );
				return;
			}
			if( lockContent != null && !lockSha.equals( expectedSha ) )
			{
				respond( exchange, 409, "{\"message\":\"sha mismatch\"}" );
				return;
			}
			if( lockContent == null && expectedSha != null )
			{
				respond( exchange, 409, "{\"message\":\"sha for missing file\"}" );
				return;
			}
			boolean creation = lockContent == null;
			lockContent = new String( Base64.getDecoder().decode( body.path( "content" ).asText() ), StandardCharsets.UTF_8 );
			lockSha = "sha-" + (++shaCounter);
			respond( exchange, creation ? 201 : 200, "{\"content\":{\"sha\":\"" + lockSha + "\"}}" );
			return;
		}
		respond( exchange, 405, "{\"message\":\"method\"}" );
	}

	private void respond( HttpExchange exchange, int status, String body ) throws IOException
	{
		byte[] bytes = body.getBytes( StandardCharsets.UTF_8 );
		exchange.getResponseHeaders().set( "Content-Type", "application/json" );
		exchange.sendResponseHeaders( status, bytes.length );
		try (OutputStream out = exchange.getResponseBody())
		{
			out.write( bytes );
		}
	}
}
