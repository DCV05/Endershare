package jgit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpServer;

class WorldCopiesTest
{
	@TempDir
	Path temporaryDirectory;

	private Path gitHub;
	private Path server;

	@BeforeEach
	void aWorldWithItsCopyOnGitHub() throws Exception
	{
		System.setProperty( "endershare.dataDirectory", temporaryDirectory.resolve( "data" ).toString() );
		assertTrue( TokenStore.saveUserData( "host", "host@example.test", "local-token" ) );
		gitHub = temporaryDirectory.resolve( "github.git" );
		Git.init().setBare( true ).setDirectory( gitHub.toFile() ).call().close();
		server = Files.createDirectories( temporaryDirectory.resolve( "server" ) );
		assertTrue( GitUtils.createRepoInPath( server ) );
		assertTrue( GitUtils.linkLocalRepoToExternal( gitHub.toUri().toString(), "unused", server ) );
	}

	@AfterEach
	void closeSession()
	{
		TokenStore.invalidateSession();
		System.clearProperty( "endershare.dataDirectory" );
		System.clearProperty( "endershare.githubApiBase" );
	}

	private void write( String file, String content ) throws Exception
	{
		Files.createDirectories( server.resolve( file ).getParent() );
		Files.writeString( server.resolve( file ), content );
	}

	private WorldCopies.Copy copy() throws Exception
	{
		GitUtils.BackupPushResult done = GitUtils.commitAndPush( server, false );
		assertTrue( done.success(), done.message() );
		try (Git git = Git.open( server.toFile() ))
		{
			return new WorldCopies.Copy( git.getRepository().resolve( "HEAD" ).name(), Instant.now(), "host" );
		}
	}

	/** Lo que se encuentra otro al descargar el mundo. */
	private Path downloaded() throws Exception
	{
		Path other = temporaryDirectory.resolve( "other-" + System.nanoTime() );
		Git.cloneRepository().setURI( gitHub.toUri().toString() ).setDirectory( other.toFile() ).call().close();
		return other;
	}

	@Test
	void theWorldGoesBackWholeAndTheRestStays() throws Exception
	{
		write( "world/level.dat", "lunes" );
		write( "world/region/r.0.0.mca", "la casa" );
		write( "mods/uno.jar", "mod viejo" );
		WorldCopies.Copy monday = copy();
		write( "world/level.dat", "martes" );
		write( "world/region/r.0.0.mca", "la casa quemada" );
		write( "world/region/r.1.0.mca", "zona nueva" );
		write( "mods/uno.jar", "mod nuevo" );
		write( HostLock.LOCK_FILE_PATH, "{\"host\":\"host\"}" );
		WorldCopies.Copy tuesday = copy();

		GitUtils.BackupPushResult back = WorldCopies.goBackTo( server, monday );
		assertTrue( back.success(), back.message() );

		for( Path world : List.of( server, downloaded() ) )
		{
			assertEquals( "lunes", Files.readString( world.resolve( "world/level.dat" ) ) );
			assertEquals( "la casa", Files.readString( world.resolve( "world/region/r.0.0.mca" ) ) );
			assertFalse( Files.exists( world.resolve( "world/region/r.1.0.mca" ) ), "lo que no existia aquel dia no puede quedarse" );
			assertEquals( "mod nuevo", Files.readString( world.resolve( "mods/uno.jar" ) ) );
			assertEquals( "{\"host\":\"host\"}", Files.readString( world.resolve( HostLock.LOCK_FILE_PATH ) ) );
		}

		// Arrepentirse: lo del martes no se ha perdido
		assertTrue( WorldCopies.goBackTo( server, tuesday ).success() );
		assertEquals( "la casa quemada", Files.readString( server.resolve( "world/region/r.0.0.mca" ) ) );
		assertEquals( "zona nueva", Files.readString( server.resolve( "world/region/r.1.0.mca" ) ) );
	}

	@Test
	void ifItDoesNotReachGitHubTheWorldStaysAsItWas() throws Exception
	{
		write( "world/level.dat", "lunes" );
		WorldCopies.Copy monday = copy();
		write( "world/level.dat", "martes" );
		write( "world/region/r.1.0.mca", "zona nueva" );
		copy();
		Path renamed = Files.move( gitHub, temporaryDirectory.resolve( "caido.git" ) );

		GitUtils.BackupPushResult back = WorldCopies.goBackTo( server, monday );

		assertFalse( back.success() );
		assertEquals( "martes", Files.readString( server.resolve( "world/level.dat" ) ) );
		assertEquals( "zona nueva", Files.readString( server.resolve( "world/region/r.1.0.mca" ) ) );
		Files.move( renamed, gitHub );
		assertEquals( GitUtils.SyncState.UP_TO_DATE, GitUtils.syncState( server ) );
	}

	@Test
	void aCopyWithoutAWorldIsRefused() throws Exception
	{
		write( "mods/uno.jar", "solo mods" );
		WorldCopies.Copy empty = copy();
		write( "world/level.dat", "lunes" );
		copy();
		assertFalse( WorldCopies.goBackTo( server, empty ).success() );
		assertEquals( "lunes", Files.readString( server.resolve( "world/level.dat" ) ) );
	}

	@Test
	void theListKeepsTheLastHourThenHoursThenDays()
	{
		Instant now = Instant.parse( "2026-12-30T20:55:00Z" );
		List<WorldCopies.Copy> every10Minutes = new ArrayList<>();
		for( int back = 0; back < 6 * 24 * 4; back++ )
			every10Minutes.add( new WorldCopies.Copy( "c" + back, now.minus( Duration.ofMinutes( 10L * back ) ), "host" ) );

		List<WorldCopies.Copy> shown = WorldCopies.thin( every10Minutes, now );

		assertEquals( List.of( "c0", "c1", "c2", "c3", "c4", "c5" ), shown.subList( 0, 6 ).stream().map( WorldCopies.Copy::commit ).toList() );
		assertTrue( shown.size() > 6 + 20 && shown.size() < 6 + 24 + 6, "demasiadas o muy pocas: " + shown.size() );
		for( int index = 1; index < shown.size(); index++ )
			assertTrue( shown.get( index ).at().isBefore( shown.get( index - 1 ).at() ) );
	}

	@Test
	void onlyRealCopiesAreListed() throws Exception
	{
		HttpServer api = HttpServer.create( new InetSocketAddress( "127.0.0.1", 0 ), 0 );
		String when = Instant.now().minusSeconds( 60 ).toString();
		String[] messages = { "World backup 1/1 by a@b.c on 2026-12-30", "Endershare: DCV05 is hosting", "World backup: joined, keeping the world of the running host",
				"World back to the copy of 2026-12-29T10:00:00Z (abc1234)" };
		StringBuilder commits = new StringBuilder( "[" );
		for( int index = 0; index < messages.length; index++ )
			commits.append( index == 0 ? "" : "," ).append( "{\"sha\":\"sha" ).append( index ).append( "\",\"commit\":{\"message\":\"" ).append( messages[index] )
					.append( "\",\"author\":{\"name\":\"DCV05\",\"date\":\"" ).append( when ).append( "\"}}}" );
		commits.append( "]" );
		api.createContext( "/", exchange ->
		{
			boolean older = exchange.getRequestURI().getQuery().contains( "until" );
			byte[] body = (older ? "[]" : commits.toString()).getBytes( StandardCharsets.UTF_8 );
			exchange.sendResponseHeaders( 200, body.length );
			exchange.getResponseBody().write( body );
			exchange.close();
		} );
		api.start();
		System.setProperty( "endershare.githubApiBase", "http://127.0.0.1:" + api.getAddress().getPort() );
		try
		{
			assertEquals( List.of( "sha0", "sha3" ), WorldCopies.of( "DCV05/farmland_mc" ).stream().map( WorldCopies.Copy::commit ).toList() );
		}
		finally
		{
			api.stop( 0 );
		}
	}
}
