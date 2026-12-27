package e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import app.WorldStatusScanner;
import jgit.GitUtils;
import jgit.HostLock;
import jgit.TokenStore;
import view.MainFrame;

/**
 * El flujo real de dos amigos, entero y sin red: el host enlaza el mundo,
 * coge el candado, publica su direccion y su aforo; el invitado lo ve con el
 * escaner, no puede arrancar mientras tanto, y hereda el rol cuando el host
 * cierra. GitHub es {@link MockGitHub}; el repo del mundo es un bare local.
 *
 * <p>Cada peer es un data-dir distinto (la identidad y la sesion viven ahi),
 * cambiado via la system property {@code endershare.dataDirectory} que ya usan el
 * resto de tests.</p>
 */
class TwoPeerFlowTest
{
	@TempDir
	Path temporaryDirectory;

	private MockGitHub github;

	/**
	 * La carpeta de datos se aisla ANTES que nada.
	 *
	 * <p>Se aislaba dentro del ensayo. Si algo fallaba antes de esa linea, el
	 * {@code tearDown} se ejecutaba igual y su
	 * {@link TokenStore#invalidateSession()} borraba la sesion de GitHub <b>de
	 * verdad</b> de quien estuviera corriendo los tests.</p>
	 */
	@BeforeEach
	void isolateTheDataDirectory() throws Exception
	{
		System.setProperty( "endershare.dataDirectory",
				java.nio.file.Files.createDirectories( temporaryDirectory.resolve( "data" ) ).toString() );
	}

	@AfterEach
	void tearDownSession()
	{
		TokenStore.invalidateSession();
		System.clearProperty( "endershare.dataDirectory" );
		System.clearProperty( "endershare.githubApiBase" );
		HostLock.clearPublishedDetails();
		HostLock.setPingerForTests( null );
		MainFrame.serverOpenedDirectory = null;
		if( github != null )
			github.close();
	}

	/** Cambia de peer: su data-dir y su sesion de GitHub propios. */
	private void actAs( String nickname, Path dataDirectory )
	{
		System.setProperty( "endershare.dataDirectory", dataDirectory.toString() );
		HostLock.clearPublishedDetails();
		assertTrue( TokenStore.saveUserData( nickname, nickname + "@example.test", "token-" + nickname ) );
	}

	@Test
	void hostPublishesGuestSeesAndInheritsTheWorld() throws Exception
	{
		github = MockGitHub.start();
		System.setProperty( "endershare.githubApiBase", github.baseUrl() );
		String worldRepo = "dcv/farmland";
		github.registerRepository( worldRepo );

		Path remote = temporaryDirectory.resolve( "remote.git" );
		try (Git ignored = Git.init().setBare( true ).setDirectory( remote.toFile() ).call())
		{
		}

		// ---- El HOST enlaza su mundo y lo sube -----------------------------
		Path hostData = Files.createDirectories( temporaryDirectory.resolve( "data-host" ) );
		Path hostServer = Files.createDirectories( temporaryDirectory.resolve( "host-server" ) );
		actAs( "hostA", hostData );
		Files.writeString( hostServer.resolve( "world.txt" ), "world-v1\n" );
		Files.createDirectories( hostServer.resolve( "world" ) );
		Files.writeString( hostServer.resolve( "world/level.dat" ), "level-v1\n" );

		assertTrue( GitUtils.createRepoInPath( hostServer ) );
		assertTrue( GitUtils.linkLocalRepoToExternal( remote.toUri().toString(), "unused", hostServer ) );

		// ---- El HOST reclama el hosting con su direccion dentro ------------
		// El server del host "contesta" al ping: es la prueba de vida
		HostLock.setPingerForTests( address -> new app.ServerPing.Result( true, 1, 4, "1.21.7" ) );
		HostLock.publishDetails( new HostLock.HostDetails( "farm.craft.ply.gg:25565", -1, -1, "1.21.7" ) );
		HostLock.AcquireResult acquired = HostLock.acquire( worldRepo );
		assertTrue( acquired.acquired(), acquired.message() );
		assertEquals( "farm.craft.ply.gg:25565", github.currentLease( worldRepo ).path( "address" ).asText() );
		assertEquals( "hostA", github.currentLease( worldRepo ).path( "host" ).asText() );

		// ---- El INVITADO ve el mundo vivo con el escaner -------------------
		Path guestData = Files.createDirectories( temporaryDirectory.resolve( "data-guest" ) );
		actAs( "guestB", guestData );

		WorldStatusScanner scanner = new WorldStatusScanner( () -> List.of( worldRepo ), HostLock::readStatus, null );
		scanner.tick();
		WorldStatusScanner.WorldStatus seen = scanner.statusOf( worldRepo ).orElseThrow();
		assertTrue( seen.hosted() );
		assertFalse( seen.mine() );
		assertEquals( "hostA", seen.hostNickname() );
		assertEquals( "farm.craft.ply.gg:25565", seen.details().tunnelAddress() );
		assertEquals( 1, seen.details().onlinePlayers() );
		assertEquals( "1.21.7", seen.details().minecraftVersion() );

		// ---- El candado impide el doble hosting ----------------------------
		HostLock.AcquireResult refused = HostLock.acquire( worldRepo );
		assertFalse( refused.acquired() );
		assertTrue( refused.blockedByPeer() );
		assertTrue( refused.message().contains( "hostA" ) );

		// ---- El invitado clona el mundo y esta al dia ----------------------
		Path guestServer = temporaryDirectory.resolve( "guest-server" );
		try (Git clone = Git.cloneRepository().setURI( remote.toUri().toString() )
				.setDirectory( guestServer.toFile() ).call())
		{
		}
		assertEquals( "world-v1\n", Files.readString( guestServer.resolve( "world.txt" ) ) );

		// ---- El HOST juega, guarda y cierra --------------------------------
		actAs( "hostA", hostData );
		Files.writeString( hostServer.resolve( "world.txt" ), "world-v2\n" );
		MainFrame.serverOpenedDirectory = hostServer.toFile();
		assertTrue( GitUtils.autoCommitAndPush( true ) );
		assertTrue( HostLock.release( worldRepo ) );

		// ---- El INVITADO hereda: pull del mundo nuevo y candado propio -----
		actAs( "guestB", guestData );
		scanner.refreshNow();
		scanner.tick();
		assertFalse( scanner.statusOf( worldRepo ).orElseThrow().hosted() );

		assertTrue( GitUtils.pull( guestServer ) );
		assertEquals( "world-v2\n", Files.readString( guestServer.resolve( "world.txt" ) ) );

		HostLock.AcquireResult inherited = HostLock.acquire( worldRepo );
		assertTrue( inherited.acquired(), inherited.message() );
		HostLock.Status mine = HostLock.readStatus( worldRepo );
		assertTrue( mine.locked() && mine.mine() );
		assertNotNull( github.currentLease( worldRepo ) );
		assertTrue( HostLock.release( worldRepo ) );
		// El fichero se queda como marca de mundo Endershare, con host vacio
		assertTrue( github.currentLease( worldRepo ).path( "host" ).isNull() );
	}

	@Test
	void aCrashedHostWhoseServerStopsAnsweringCanBeTakenOver() throws Exception
	{
		github = MockGitHub.start();
		System.setProperty( "endershare.githubApiBase", github.baseUrl() );
		String worldRepo = "dcv/farmland";
		github.registerRepository( worldRepo );

		Path hostData = Files.createDirectories( temporaryDirectory.resolve( "data-host" ) );
		actAs( "hostA", hostData );
		java.util.concurrent.atomic.AtomicBoolean alive = new java.util.concurrent.atomic.AtomicBoolean( true );
		HostLock.setPingerForTests( address -> alive.get() ? new app.ServerPing.Result( true, 0, 4, "1.21.7" )
				: app.ServerPing.Result.unreachable() );
		HostLock.publishDetails( new HostLock.HostDetails( "farm.craft.ply.gg:25565", -1, -1, "1.21.7" ) );
		assertTrue( HostLock.acquire( worldRepo ).acquired() );

		// El host "muere" sin liberar: su server deja de contestar. Al principio
		// solo es "no contesta", y no se releva a nadie sin que lo pida la persona
		Path guestData = Files.createDirectories( temporaryDirectory.resolve( "data-guest" ) );
		actAs( "guestB", guestData );
		assertTrue( HostLock.readStatus( worldRepo ).reachable() );
		alive.set( false );
		HostLock.AcquireResult refused = HostLock.acquire( worldRepo );
		assertFalse( refused.acquired() );
		assertTrue( refused.blockedByPeer() );
		assertTrue( refused.canTakeOver(), "un host mudo se puede relevar a mano" );

		// …hasta que pasa el plazo: el escaner lo marca stale y acquire releva solo.
		// El plazo se acorta a cero para no esperar diez minutos de reloj
		HostLock.setTakeoverSecondsForTests( 0 );
		HostLock.Status stale = HostLock.readStatus( worldRepo );
		assertTrue( stale.locked() && stale.stale() );

		HostLock.AcquireResult takeover = HostLock.acquire( worldRepo );
		assertTrue( takeover.acquired(), takeover.message() );
		assertTrue( takeover.message().contains( "hostA" ) );
	}
}
