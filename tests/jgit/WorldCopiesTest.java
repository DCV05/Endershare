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

	/** Se va la luz jugando, se reabre y se vuelve a una copia: lo ultimo solo estaba en el disco. */
	@Test
	void whatWasPlayedAndNeverCopiedIsCopiedBeforeGoingBack() throws Exception
	{
		write( "world/level.dat", "lunes" );
		write( "world/region/r.0.0.mca", "la casa" );
		write( "world/region/r.5.5.mca", "igual los dos dias" );
		WorldCopies.Copy monday = copy();
		write( "world/level.dat", "martes" );
		copy();
		write( "world/region/r.0.0.mca", "dos horas mas" );
		write( "world/region/r.5.5.mca", "el tesoro" );
		write( "world/region/r.9.9.mca", "zona nueva" );

		assertTrue( WorldCopies.goBackTo( server, monday ).success() );

		assertEquals( "la casa", Files.readString( server.resolve( "world/region/r.0.0.mca" ) ) );
		assertEquals( "igual los dos dias", Files.readString( server.resolve( "world/region/r.5.5.mca" ) ) );
		assertFalse( Files.exists( server.resolve( "world/region/r.9.9.mca" ) ) );
		try (Git git = Git.open( gitHub.toFile() ))
		{
			String justBefore = git.getRepository().resolve( "HEAD~1" ).name();
			assertTrue( WorldCopies.goBackTo( server, new WorldCopies.Copy( justBefore, Instant.now(), "host" ) ).success() );
		}
		assertEquals( "dos horas mas", Files.readString( server.resolve( "world/region/r.0.0.mca" ) ) );
		assertEquals( "el tesoro", Files.readString( server.resolve( "world/region/r.5.5.mca" ) ) );
		assertEquals( "zona nueva", Files.readString( server.resolve( "world/region/r.9.9.mca" ) ) );
	}

	@Test
	void ifWhatIsHereCannotBeCopiedNothingIsTouched() throws Exception
	{
		write( "world/level.dat", "lunes" );
		WorldCopies.Copy monday = copy();
		write( "world/level.dat", "martes" );
		copy();
		write( "world/region/r.0.0.mca", "sin copiar" );
		write( "config/mod.toml", "ajuste sin copiar" );
		Files.move( gitHub, temporaryDirectory.resolve( "caido.git" ) );

		assertFalse( WorldCopies.goBackTo( server, monday ).success() );

		assertEquals( "martes", Files.readString( server.resolve( "world/level.dat" ) ) );
		assertEquals( "sin copiar", Files.readString( server.resolve( "world/region/r.0.0.mca" ) ) );
		assertEquals( "ajuste sin copiar", Files.readString( server.resolve( "config/mod.toml" ) ) );
	}

	/** El proceso muere con medio mundo cambiado y el cerrojo de Git puesto. */
	@Test
	void aReturnCutHalfwayIsUndoneBeforeAnythingIsCopied() throws Exception
	{
		write( "world/level.dat", "lunes" );
		write( "world/region/r.0.0.mca", "la casa" );
		write( "world/region/r.7.7.mca", "borrada el martes" );
		WorldCopies.Copy monday = copy();
		write( "world/level.dat", "martes" );
		write( "world/region/r.0.0.mca", "la casa grande" );
		Files.delete( server.resolve( "world/region/r.7.7.mca" ) );
		WorldCopies.Copy tuesday = copy();
		// A mitad: una region ya es del lunes, ha vuelto la borrada y el resto sigue igual
		write( "world/region/r.0.0.mca", "la casa" );
		write( "world/region/r.7.7.mca", "borrada el martes" );
		Files.createFile( server.resolve( ".git/index.lock" ) );
		leftBy( null, tuesday, monday );

		GitUtils.BackupPushResult next = GitUtils.commitAndPush( server, false, true );
		assertTrue( next.success(), next.message() );

		for( Path world : List.of( server, downloaded() ) )
		{
			assertEquals( "la casa grande", Files.readString( world.resolve( "world/region/r.0.0.mca" ) ) );
			assertFalse( Files.exists( world.resolve( "world/region/r.7.7.mca" ) ) );
		}
		assertFalse( Files.exists( server.resolve( ".git/endershare-going-back" ) ) );
	}

	/** Deshacer fallo en esta misma ventana: no se copia la mezcla, y se deshace en cuanto se puede. */
	@Test
	void aWorldLeftHalfwayIsNeitherCopiedNorStartedUntilItIsPutRight() throws Exception
	{
		write( "world/level.dat", "lunes" );
		write( "world/region/r.0.0.mca", "la casa" );
		WorldCopies.Copy monday = copy();
		write( "world/level.dat", "martes" );
		write( "world/region/r.0.0.mca", "la casa grande" );
		WorldCopies.Copy tuesday = copy();
		write( "world/region/r.0.0.mca", "la casa" );
		leftBy( ProcessHandle.current(), tuesday, monday );
		org.junit.jupiter.api.Assumptions.assumeTrue( server.resolve( "world/region" ).toFile().setWritable( false ) );
		try
		{
			assertFalse( GitUtils.commitAndPush( server, false, true ).success() );
			assertFalse( GitUtils.alignWithRemote( server ).ready() );
			assertEquals( "la casa grande", Files.readString( downloaded().resolve( "world/region/r.0.0.mca" ) ) );
		}
		finally
		{
			server.resolve( "world/region" ).toFile().setWritable( true );
		}

		assertTrue( GitUtils.alignWithRemote( server ).ready() );
		assertEquals( "la casa grande", Files.readString( server.resolve( "world/region/r.0.0.mca" ) ) );
	}

	/** Entre el corte y hoy se jugo con otro programa: deshacer no puede llevarse esa partida. */
	@Test
	void whatWasPlayedOnTopOfAnOldMarkIsKept() throws Exception
	{
		write( "world/level.dat", "lunes" );
		WorldCopies.Copy monday = copy();
		write( "world/level.dat", "martes" );
		WorldCopies.Copy tuesday = copy();
		write( "world/level.dat", "dos dias de partida" );
		leftBy( null, tuesday, monday );

		assertTrue( GitUtils.alignWithRemote( server ).ready() );

		try (Git git = Git.open( server.toFile() ))
		{
			var kept = git.getRepository().getRefDatabase().getRefsByPrefix( WorldCopies.KEPT );
			assertEquals( 1, kept.size() );
			git.checkout().setStartPoint( kept.get( 0 ).getName() ).addPath( "world/level.dat" ).call();
		}
		assertEquals( "dos dias de partida", Files.readString( server.resolve( "world/level.dat" ) ) );
	}

	/** Y si ademas se copio, el mundo bueno es el de ahora: no se vuelve atras. */
	@Test
	void anOldMarkUndoesNothingOnceAnotherCopyWasMade() throws Exception
	{
		write( "world/level.dat", "lunes" );
		WorldCopies.Copy monday = copy();
		write( "world/level.dat", "martes" );
		WorldCopies.Copy tuesday = copy();
		write( "world/level.dat", "miercoles" );
		copy();
		leftBy( null, tuesday, monday );

		assertTrue( GitUtils.alignWithRemote( server ).ready() );

		assertEquals( "miercoles", Files.readString( server.resolve( "world/level.dat" ) ) );
		assertFalse( Files.exists( server.resolve( ".git/endershare-going-back" ) ) );
	}

	/** Un apagon justo al empezar: la marca esta, pero vacia o a medio escribir. */
	@Test
	void aMarkCutShortStillPutsTheWorldRight() throws Exception
	{
		write( "world/level.dat", "lunes" );
		write( "world/region/r.7.7.mca", "borrada el martes" );
		copy();
		write( "world/level.dat", "martes" );
		Files.delete( server.resolve( "world/region/r.7.7.mca" ) );
		WorldCopies.Copy tuesday = copy();
		for( String mark : List.of( "", "12 1970", "12 1970-01-01T00:00:01Z\n" + tuesday.commit() + "\nabc" ) )
		{
			write( "world/level.dat", "lunes" );
			write( "world/region/r.7.7.mca", "borrada el martes" );
			Files.writeString( server.resolve( ".git/endershare-going-back" ), mark );

			assertTrue( GitUtils.commitAndPush( server, false, true ).success(), mark );

			assertEquals( "martes", Files.readString( downloaded().resolve( "world/level.dat" ) ), mark );
			assertFalse( Files.exists( server.resolve( "world/region/r.7.7.mca" ) ), mark );
		}
	}

	@Test
	void anotherWindowGoingBackIsLeftAlone() throws Exception
	{
		write( "world/level.dat", "lunes" );
		WorldCopies.Copy monday = copy();
		write( "world/level.dat", "martes" );
		WorldCopies.Copy tuesday = copy();
		write( "world/level.dat", "lo que escribe la otra ventana" );
		Files.createFile( server.resolve( ".git/index.lock" ) );
		// El proceso que lanzo las pruebas: vivo y distinto de este
		leftBy( ProcessHandle.current().parent().orElseThrow(), tuesday, monday );

		assertFalse( GitUtils.commitAndPush( server, false, true ).success() );
		assertFalse( GitUtils.alignWithRemote( server ).ready() );

		assertEquals( "lo que escribe la otra ventana", Files.readString( server.resolve( "world/level.dat" ) ) );
		assertTrue( Files.exists( server.resolve( ".git/index.lock" ) ) );
	}

	/** El registro de quien rompe cada bloque ya no se copia, pero las copias viejas lo llevan. */
	@Test
	void whatIsNoLongerCopiedStaysAsItIsHere() throws Exception
	{
		write( "world/level.dat", "lunes" );
		write( "world/ledger.sqlite", "registro del lunes" );
		assertTrue( GitUtils.ensureBackupIgnoreFile( server ) );
		WorldCopies.Copy monday;
		try (Git git = Git.open( server.toFile() ))
		{
			Files.deleteIfExists( server.resolve( ".git/info/exclude" ) );
			Path ignore = server.resolve( ".gitignore" );
			String rules = Files.exists( ignore ) ? Files.readString( ignore ) : "";
			Files.deleteIfExists( ignore );
			git.add().addFilepattern( "world" ).call();
			String commit = git.commit().setMessage( "World backup 1/1" ).setAuthor( "h", "h@x" ).setCommitter( "h", "h@x" ).call().name();
			monday = new WorldCopies.Copy( commit, Instant.now(), "host" );
			git.rm().setCached( true ).addFilepattern( "world/ledger.sqlite" ).call();
			git.commit().setMessage( "World backup 1/1" ).setAuthor( "h", "h@x" ).setCommitter( "h", "h@x" ).call();
			Files.writeString( ignore, rules );
		}
		write( "world/level.dat", "martes" );
		write( "world/ledger.sqlite", "registro de hoy" );
		copy();

		assertTrue( WorldCopies.goBackTo( server, monday ).success() );

		assertEquals( "lunes", Files.readString( server.resolve( "world/level.dat" ) ) );
		assertEquals( "registro de hoy", Files.readString( server.resolve( "world/ledger.sqlite" ) ) );
	}

	/** Descargado con otro programa y nunca arrancado aqui: sus ajustes no estaban protegidos. */
	@Test
	void theSettingsOfThisComputerAreNotUploaded() throws Exception
	{
		write( "world/level.dat", "lunes" );
		write( "server.properties", "server-port=25565" );
		WorldCopies.Copy monday = copy();
		write( "world/level.dat", "martes" );
		copy();
		Path mine = temporaryDirectory.resolve( "mio" );
		Git.cloneRepository().setURI( gitHub.toUri().toString() ).setDirectory( mine.toFile() ).call().close();
		Files.writeString( mine.resolve( "server.properties" ), "server-port=25999" );

		assertTrue( WorldCopies.goBackTo( mine, monday ).success() );

		assertEquals( "server-port=25999", Files.readString( mine.resolve( "server.properties" ) ) );
		assertEquals( "server-port=25565", Files.readString( downloaded().resolve( "server.properties" ) ) );
	}

	/** @param owner quien estaba volviendo, o {@code null} si ya no existe */
	private void leftBy( ProcessHandle owner, WorldCopies.Copy from, WorldCopies.Copy to ) throws Exception
	{
		String run = owner == null ? "1 1970-01-01T00:00:01Z" : WorldCopies.runOf( owner );
		Files.writeString( server.resolve( ".git/endershare-going-back" ), run + "\n" + from.commit() + "\n" + to.commit() + "\n" );
	}

	@Test
	void aReturnThatFailsWritingLeavesNothingOfTheOtherCopy() throws Exception
	{
		write( "world/level.dat", "lunes" );
		write( "world/region/r.7.7.mca", "borrada el martes" );
		write( "world/zz/last.dat", "lunes" );
		WorldCopies.Copy monday = copy();
		write( "world/level.dat", "martes" );
		Files.delete( server.resolve( "world/region/r.7.7.mca" ) );
		write( "world/zz/last.dat", "martes" );
		copy();
		org.junit.jupiter.api.Assumptions.assumeTrue( server.resolve( "world/zz" ).toFile().setWritable( false ) );
		try
		{
			assertFalse( WorldCopies.goBackTo( server, monday ).success() );
		}
		finally
		{
			server.resolve( "world/zz" ).toFile().setWritable( true );
		}
		assertEquals( "martes", Files.readString( server.resolve( "world/level.dat" ) ) );
		assertFalse( Files.exists( server.resolve( "world/region/r.7.7.mca" ) ) );
	}

	/** El dialogo promete que el mundo que se deja sigue en la lista. */
	@Test
	void theWorldLeftBehindStaysInTheList()
	{
		Instant now = Instant.parse( "2026-12-30T22:30:00Z" );
		List<WorldCopies.Copy> copies = List.of(
				new WorldCopies.Copy( "vuelta", Instant.parse( "2026-12-30T19:20:00Z" ), "host", WorldCopies.Origin.RETURN ),
				new WorldCopies.Copy( "lo que se dejo", Instant.parse( "2026-12-30T19:05:00Z" ), "host" ),
				new WorldCopies.Copy( "sobra", Instant.parse( "2026-12-30T19:02:00Z" ), "host" ),
				new WorldCopies.Copy( "hora antes", Instant.parse( "2026-12-30T18:55:00Z" ), "host" ) );
		assertEquals( List.of( "vuelta", "lo que se dejo", "hora antes" ),
				WorldCopies.thin( copies, now ).stream().map( WorldCopies.Copy::commit ).toList() );
	}

	/** Dos jugaron a la vez: lo del otro quedo en su rama, y desde la lista se puede poner. */
	@Test
	void whatAnotherComputerUploadedCanBePutBack() throws Exception
	{
		write( "world/level.dat", "lunes" );
		copy();
		String aside;
		Path other = temporaryDirectory.resolve( "otro" );
		try (Git git = Git.cloneRepository().setURI( gitHub.toUri().toString() ).setDirectory( other.toFile() ).call())
		{
			git.checkout().setCreateBranch( true ).setName( "other-copy-Vikkavv-1" ).call();
			Files.createDirectories( other.resolve( "world/region" ) );
			Files.writeString( other.resolve( "world/region/r.3.3.mca" ), "el muro" );
			git.add().addFilepattern( "." ).call();
			aside = git.commit().setMessage( "World backup 1/1" ).setAuthor( "Vikkavv", "v@x" ).setCommitter( "Vikkavv", "v@x" ).call().name();
			git.push().add( "other-copy-Vikkavv-1" ).call();
		}
		write( "world/level.dat", "martes" );
		copy();

		assertTrue( WorldCopies.goBackTo( server, new WorldCopies.Copy( aside, Instant.now(), "Vikkavv", WorldCopies.Origin.ASIDE ) ).success() );

		assertEquals( "el muro", Files.readString( downloaded().resolve( "world/region/r.3.3.mca" ) ) );
		assertEquals( "lunes", Files.readString( server.resolve( "world/level.dat" ) ) );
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
				"World back to the copy of 2026-12-29T10:00:00Z (abc1234)", "World backup 1/2 by a@b.c on 2026-12-30", "World backup 2/2 by a@b.c on 2026-12-30" };
		StringBuilder commits = new StringBuilder( "[" );
		for( int index = 0; index < messages.length; index++ )
			commits.append( index == 0 ? "" : "," ).append( "{\"sha\":\"sha" ).append( index ).append( "\",\"commit\":{\"message\":\"" ).append( messages[index] )
					.append( "\",\"author\":{\"name\":\"DCV05\",\"date\":\"" ).append( when ).append( "\"}}}" );
		commits.append( "]" );
		api.createContext( "/", exchange ->
		{
			String asked  = exchange.getRequestURI().toString();
			String answer = asked.contains( "/git/matching-refs/heads/other-copy-" ) ? "[{\"ref\":\"refs/heads/other-copy-Vikkavv-1\",\"object\":{\"sha\":\"victor\"}}]"
					: asked.contains( "/git/commits/victor" ) ? "{\"author\":{\"name\":\"Vikkavv\",\"date\":\"" + Instant.now().minusSeconds( 7200 ) + "\"}}"
					: asked.contains( "until" ) ? "[]" : commits.toString();
			byte[] body   = answer.getBytes( StandardCharsets.UTF_8 );
			exchange.sendResponseHeaders( 200, body.length );
			exchange.getResponseBody().write( body );
			exchange.close();
		} );
		api.start();
		System.setProperty( "endershare.githubApiBase", "http://127.0.0.1:" + api.getAddress().getPort() );
		try
		{
			List<WorldCopies.Copy> listed = WorldCopies.of( "DCV05/farmland_mc" );
			assertEquals( List.of( "sha0", "sha3", "sha5", "victor" ), listed.stream().map( WorldCopies.Copy::commit ).toList() );
			assertEquals( new WorldCopies.Copy( "victor", listed.get( 3 ).at(), "Vikkavv", WorldCopies.Origin.ASIDE ), listed.get( 3 ) );
		}
		finally
		{
			api.stop( 0 );
		}
	}
}
