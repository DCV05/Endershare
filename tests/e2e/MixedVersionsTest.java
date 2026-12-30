package e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import jgit.HostLock;
import jgit.TokenStore;

/**
 * Dos amigos con versiones distintas. El 30-dic-2026 una 1.8.5 y una 1.10.0
 * tuvieron el mismo mundo abierto a la vez: cada una dejaba su aviso en un
 * sitio de GitHub y ninguna miraba el de la otra.
 */
class MixedVersionsTest
{
	private static final String WORLD = "dcv/farmland";

	@TempDir
	Path temporaryDirectory;

	private MockGitHub github;

	@BeforeEach
	void openSession() throws Exception
	{
		System.setProperty( "endershare.dataDirectory",
				Files.createDirectories( temporaryDirectory.resolve( "data" ) ).toString() );
		assertTrue( TokenStore.saveUserData( "daniel", "daniel@example.test", "token" ) );
		github = MockGitHub.start();
		System.setProperty( "endershare.githubApiBase", github.baseUrl() );
		github.registerRepository( WORLD );
		HostLock.setPingerForTests( address -> new app.ServerPing.Result( true, 1, 20, "1.19" ) );
		HostLock.publishDetails( new HostLock.HostDetails( "farm.craft.ply.gg", -1, -1, "1.19" ) );
	}

	@AfterEach
	void closeSession()
	{
		HostLock.release( WORLD );
		TokenStore.invalidateSession();
		System.clearProperty( "endershare.dataDirectory" );
		System.clearProperty( "endershare.githubApiBase" );
		HostLock.clearPublishedDetails();
		HostLock.setPingerForTests( null );
		github.close();
	}

	@Test
	void aWorldOpenedWithAnOldVersionIsSeenAndNotOpenedTwice() throws Exception
	{
		github.oldVersionOpens( WORLD, "victor", Duration.ofMinutes( 3 ) );

		HostLock.Status seen = HostLock.readStatus( WORLD );
		assertTrue( seen.locked() );
		assertFalse( seen.mine() );
		assertEquals( "victor", seen.hostNickname() );
		assertEquals( "old.craft.ply.gg", seen.details().tunnelAddress() );

		HostLock.AcquireResult refused = HostLock.acquire( WORLD, true );
		assertFalse( refused.acquired() );
		assertTrue( refused.blockedByPeer() );
		assertFalse( refused.canTakeOver(), "su partida esta viva: no se releva" );
		assertTrue( refused.message().contains( "victor" ), refused.message() );
		assertNull( github.currentLease( WORLD ), "no se deja un aviso de algo que no se ha abierto" );
	}

	/** No saber desde cuando lo tiene no es saber que ya no esta. */
	@Test
	void anOldNoticeWhoseAgeCannotBeReadIsNotTakenAsFree() throws Exception
	{
		github.oldVersionOpens( WORLD, "victor", Duration.ofMinutes( 2 ) );
		github.commitsAreDown = true;

		assertFalse( HostLock.acquire( WORLD ).acquired() );
		assertEquals( "victor", github.seenByOldVersions( WORLD ).path( "host_nickname" ).asText() );
		github.commitsAreDown = false;
	}

	@Test
	void whoeverOpensLeavesTheNoticeWhereOldVersionsLookAndTakesItAway() throws Exception
	{
		assertTrue( HostLock.acquire( WORLD ).acquired() );

		assertNotNull( github.seenByOldVersions( WORLD ) );
		assertEquals( "daniel", github.seenByOldVersions( WORLD ).path( "host_nickname" ).asText() );
		assertEquals( "farm.craft.ply.gg", github.seenByOldVersions( WORLD ).path( "tunnel_address" ).asText() );
		assertTrue( HostLock.readStatus( WORLD ).mine() );

		assertTrue( HostLock.release( WORLD ) );
		assertNull( github.seenByOldVersions( WORLD ) );
		assertFalse( HostLock.readStatus( WORLD ).locked() );
	}

	@Test
	void anOldNoticeThatExpiredOrIsOursDoesNotBlock() throws Exception
	{
		github.oldVersionOpens( WORLD, "victor", Duration.ofMinutes( 40 ) );
		assertFalse( HostLock.readStatus( WORLD ).locked() );
		assertTrue( HostLock.acquire( WORLD ).acquired() );
		assertTrue( HostLock.release( WORLD ) );

		// Quien acaba de actualizar tiene todavia el aviso de su propia version vieja
		github.oldVersionOpens( WORLD, "daniel", Duration.ofMinutes( 1 ) );
		assertTrue( HostLock.acquire( WORLD ).acquired() );
	}

	/** Entre versiones nuevas manda endershare.json: si dice que esta libre, lo esta. */
	@Test
	void aNoticeLeftBehindByANewVersionDoesNotBlockAnotherNewOne() throws Exception
	{
		assertTrue( HostLock.acquire( WORLD ).acquired() );
		String left = github.seenByOldVersions( WORLD ).toString();
		assertTrue( HostLock.release( WORLD ) );
		github.leaveOldNotice( WORLD, left );

		assertTrue( TokenStore.saveUserData( "victor", "victor@example.test", "token" ) );
		assertFalse( HostLock.readStatus( WORLD ).locked() );
		assertTrue( HostLock.acquire( WORLD ).acquired() );
	}
}
