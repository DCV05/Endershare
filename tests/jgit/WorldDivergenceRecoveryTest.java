package jgit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.StoredConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import view.MainFrame;

/**
 * Simulación del incidente del 24-ago-2026, extremo a extremo y con la
 * secuencia real de los hechos.
 *
 * <p>El invitado respaldó por última vez el 21 a las 15:54. El host siguió
 * jugando los días 22 y 23 y subió su mundo. El 24, el invitado arrancó: la
 * aplicación commiteó su disco ANTES de mirar si iba por detrás, GitHub
 * rechazó el envío por non-fast-forward y, con ese commit ya creado, el árbol
 * quedó limpio pero con historia propia. A partir de ahí ningún botón de la
 * aplicación podía arreglarlo: PULL WORLD sólo se rescataba con ficheros
 * sucios, y no los había.</p>
 *
 * <p>Este test recorre esa misma secuencia y exige que ahora termine sola.</p>
 */
class WorldDivergenceRecoveryTest
{
	@TempDir
	Path temporaryDirectory;

	private Path gitHub;
	private Path hostWorld;
	private Path guestWorld;

	@BeforeEach
	void openSession() throws Exception
	{
		System.setProperty( "endershare.dataDirectory", temporaryDirectory.resolve( "data" ).toString() );
		assertTrue( TokenStore.saveUserData( "host", "host@example.test", "local-token" ) );

		app.Notifier.setBackendForTests( ( title, message ) ->
		{
		} );
		gitHub = temporaryDirectory.resolve( "github.git" );
		Git.init().setBare( true ).setDirectory( gitHub.toFile() ).call().close();
	}

	@AfterEach
	void closeSession()
	{
		TokenStore.invalidateSession();
		System.clearProperty( "endershare.dataDirectory" );
		MainFrame.serverOpenedDirectory = null;
		app.WorldHealth.current().settle( app.WorldHealth.Kind.OTHER_COPY );
		app.WorldHealth.current().settle( app.WorldHealth.Kind.NOT_THE_HOST );
		app.Notifier.setBackendForTests( null );
	}

	@Test
	void aGuestLeftBehindForDaysRecoversWithoutLosingAnything() throws Exception
	{
		// --- 21-ago 15:54: los dos juegan y el invitado respalda por ultima vez
		hostWorld = worldFor( "host" );
		writeWorld( hostWorld, "mundo del 21 por la tarde" );
		backup( hostWorld );
		guestWorld = joinFrom( "guest" );
		assertEquals( "mundo del 21 por la tarde", Files.readString( guestWorld.resolve( "world/r.0.0.mca" ) ) );

		// --- 22 y 23-ago: el host sigue jugando solo y sube dos sesiones mas
		writeWorld( hostWorld, "mundo del 22 por la noche" );
		backup( hostWorld );
		writeWorld( hostWorld, "mundo del 23 a las 10:30" );
		backup( hostWorld );

		// --- 24-ago: el invitado arranca con una copia de tres dias atras.
		// Su disco trae cambios: los deja cualquier arranque, aunque no se juegue
		Files.writeString( guestWorld.resolve( "usercache.json" ), "[]" );
		Files.writeString( guestWorld.resolve( "world/level.dat" ), "estado tras el arranque del 24" );

		assertEquals( GitUtils.SyncState.BEHIND, GitUtils.syncState( guestWorld ),
				"antes de respaldar, la copia solo va por DETRAS: todavia no hay divergencia" );

		// Aqui estaba el fallo: respaldar creaba el commit que separaba las
		// historias para siempre. Ahora se alinea primero y el desfase se cierra
		GitUtils.AlignmentResult alignment = GitUtils.alignWithRemote( guestWorld );

		assertTrue( alignment.ready(), alignment.message() );
		assertEquals( GitUtils.SyncState.BEHIND, alignment.state() );
		assertEquals( "mundo del 23 a las 10:30", Files.readString( guestWorld.resolve( "world/r.0.0.mca" ) ) );
		assertEquals( GitUtils.SyncState.UP_TO_DATE, GitUtils.syncState( guestWorld ) );

		// Y su estado del 24 no se ha tirado a la basura: esta en la rama de snapshot
		assertFalse( alignment.snapshotBranch().isEmpty(), "tenia cambios en disco: hay que conservarlos" );
		assertTrue( branchNames( guestWorld ).contains( alignment.snapshotBranch() ) );
	}

	/** Ir por detrás sin nada propio en disco es el caso fácil: basta con traer el mundo. */
	@Test
	void aCleanGuestLeftBehindJustDownloadsTheWorld() throws Exception
	{
		hostWorld = worldFor( "host" );
		writeWorld( hostWorld, "mundo del 21 por la tarde" );
		backup( hostWorld );
		guestWorld = joinFrom( "guest" );

		writeWorld( hostWorld, "mundo del 23 a las 10:30" );
		backup( hostWorld );

		GitUtils.AlignmentResult alignment = GitUtils.alignWithRemote( guestWorld );

		assertTrue( alignment.ready(), alignment.message() );
		assertEquals( "", alignment.snapshotBranch(), "sin nada propio no hace falta rama" );
		assertEquals( "mundo del 23 a las 10:30", Files.readString( guestWorld.resolve( "world/r.0.0.mca" ) ) );
	}

	/** Sin red no se toca el mundo de quien juega: se para y se explica. */
	@Test
	void withoutNetworkNothingIsTouched() throws Exception
	{
		hostWorld = worldFor( "host" );
		writeWorld( hostWorld, "mundo del 21" );
		backup( hostWorld );
		guestWorld = joinFrom( "guest" );
		try (Git git = Git.open( guestWorld.toFile() ))
		{
			StoredConfig config = git.getRepository().getConfig();
			config.setString( "remote", "origin", "url", temporaryDirectory.resolve( "no-existe.git" ).toString() );
			config.save();
		}

		GitUtils.AlignmentResult alignment = GitUtils.alignWithRemote( guestWorld );

		assertFalse( alignment.ready() );
		assertEquals( GitUtils.SyncState.UNREACHABLE, alignment.state() );
		assertEquals( "mundo del 21", Files.readString( guestWorld.resolve( "world/r.0.0.mca" ) ),
				"el mundo local no se toca cuando no se puede comparar" );
	}

	/**
	 * La misma historia, pero partiendo del daño ya hecho: un peer que YA tiene
	 * el commit envenenado. Es el estado en el que se quedó atascado, y del que
	 * no se salía con ningún botón.
	 */
	@Test
	void aWorldAlreadyStuckIsRecoveredAutomaticallyAndKeepsTheOldCopy() throws Exception
	{
		hostWorld = worldFor( "host" );
		writeWorld( hostWorld, "mundo del 21 por la tarde" );
		backup( hostWorld );
		guestWorld = joinFrom( "guest" );

		writeWorld( hostWorld, "mundo del 23 a las 10:30" );
		backup( hostWorld );

		// El commit que la version anterior creaba sin preguntar
		writeWorld( guestWorld, "lo que el invitado tenia en su disco" );
		commitEverything( guestWorld, "World backup 1/1 by guest" );
		assertEquals( GitUtils.SyncState.DIVERGED, GitUtils.syncState( guestWorld ) );
		assertTrue( isCleanTree( guestWorld ),
				"el arbol queda LIMPIO: por eso el rescate por ficheros sucios nunca se disparaba" );

		// Respaldar ya no empeora las cosas: no se crea ningun commit mas
		int commitsBefore = commitCount( guestWorld );
		GitUtils.BackupPushResult blocked = GitUtils.commitAndPush( guestWorld, false );
		assertFalse( blocked.success() );
		assertEquals( commitsBefore, commitCount( guestWorld ) );

		// Y el rescate saca al peer del atasco sin perder su copia
		String snapshotBranch = GitUtils.snapshotLocalChangesAndTakeRemote( guestWorld );

		assertNotNull( snapshotBranch );
		assertFalse( snapshotBranch.isEmpty(), "su trabajo tiene que quedar en una rama" );
		assertTrue( branchNames( guestWorld ).contains( snapshotBranch ) );
		assertEquals( "mundo del 23 a las 10:30", Files.readString( guestWorld.resolve( "world/r.0.0.mca" ) ) );
		assertEquals( GitUtils.SyncState.UP_TO_DATE, GitUtils.syncState( guestWorld ) );

		// Nada se ha borrado: la copia vieja sigue recuperable desde la rama
		assertEquals( "lo que el invitado tenia en su disco", fileInBranch( guestWorld, snapshotBranch, "world/r.0.0.mca" ) );
	}

	/**
	 * El conflicto que de verdad les saltó: dos versiones de la aplicación
	 * reescribían el .gitignore versionado con bloques distintos. Ahora las
	 * reglas son locales y ese fichero deja de viajar.
	 */
	@Test
	void twoAppVersionsNoLongerFightOverTheIgnoreFile() throws Exception
	{
		hostWorld = worldFor( "host" );
		// El host trae el .gitignore contaminado por la version anterior
		Files.writeString( hostWorld.resolve( ".gitignore" ), """
				# BEGIN P2PMSS MANAGED BACKUP EXCLUDES
				/logs/
				# END P2PMSS MANAGED BACKUP EXCLUDES
				""" );
		writeWorld( hostWorld, "mundo del 21" );
		backup( hostWorld );

		guestWorld = joinFrom( "guest" );
		GitUtils.ensureBackupIgnoreFile( guestWorld );

		assertFalse( Files.exists( guestWorld.resolve( ".gitignore" ) ),
				"el .gitignore era enteramente nuestro: deja de viajar" );
		String localExclude = Files.readString( guestWorld.resolve( ".git/info/exclude" ) );
		assertTrue( localExclude.contains( "/logs/" ), localExclude );
		assertTrue( localExclude.contains( "/config/bluemap/" ), localExclude );

		// Y arrancar dos veces seguidas no deja nada que respaldar
		GitUtils.ensureBackupIgnoreFile( guestWorld );
		assertTrue( isCleanTree( guestWorld ), "dos arranques seguidos no deben ensuciar el arbol" );
	}

	/** La configuración de esta máquina no puede generar trabajo para el backup. */
	@Test
	void machineOnlySettingsDoNotDirtyTheWorld() throws Exception
	{
		hostWorld = worldFor( "host" );
		Files.writeString( hostWorld.resolve( "server.properties" ), "max-players=20" );
		Files.writeString( hostWorld.resolve( "user_jvm_args.txt" ), "-Xmx4G" );
		writeWorld( hostWorld, "mundo del 21" );
		backup( hostWorld );

		// Alguien cambia su RAM y su numero de jugadores, como haria desde el panel
		Files.writeString( hostWorld.resolve( "user_jvm_args.txt" ), "-Xmx8G" );
		Files.writeString( hostWorld.resolve( "server.properties" ), "max-players=10" );
		Files.createDirectories( hostWorld.resolve( "config/bluemap" ) );
		Files.writeString( hostWorld.resolve( "config/bluemap/plugin.conf" ), "player-render-limit: 1" );

		assertTrue( isCleanTree( hostWorld ),
				"la configuracion de esta maquina no debe aparecer como cambio del mundo" );
	}

	/**
	 * La noche del 29-ago-2026: una copia con una sesión vieja sin respaldar
	 * arranca días después de que otros peers jugaran y subieran. Su backup de
	 * arranque jamás debe decidir contra el mundo confirmado: se alinea solo,
	 * el mundo de los demás se conserva y lo local acaba en una rama snapshot.
	 */
	@Test
	void aStaleStartupBackupNeverOverwritesTheConfirmedWorld() throws Exception
	{
		hostWorld = worldFor( "host" );
		writeWorld( hostWorld, "mundo del jueves" );
		backup( hostWorld );
		guestWorld = joinFrom( "guest" );

		// Los demas juegan el viernes y suben sus sesiones
		writeWorld( hostWorld, "sesion del viernes de los peers" );
		backup( hostWorld );

		// La copia rancia guarda en disco su sesion del jueves, nunca respaldada
		writeWorld( guestWorld, "sesion de bots del jueves por la noche" );

		// Backup SIN autoridad de host: el que corre al abrir la aplicacion
		GitUtils.PrivateBackupSetupResult setup = GitUtils.configurePrivateBackup( guestWorld, "farmland", false );

		assertTrue( setup.success(), setup.message() );
		// El mundo confirmado manda, en GitHub y en el disco de la copia rancia
		assertEquals( "sesion del viernes de los peers", fileInBranch( gitHub, "master", "world/r.0.0.mca" ) );
		assertEquals( "sesion del viernes de los peers", Files.readString( guestWorld.resolve( "world/r.0.0.mca" ) ) );
		// Y la sesion vieja no se ha perdido: vive en su rama de snapshot
		String snapshot = branchNames( guestWorld ).stream()
				.filter( name -> name.startsWith( "endershare-local-snapshot-" ) )
				.findFirst().orElse( "" );
		assertFalse( snapshot.isEmpty(), "la sesion local sin respaldar debe conservarse en una rama" );
		assertEquals( "sesion de bots del jueves por la noche", fileInBranch( guestWorld, snapshot, "world/r.0.0.mca" ) );
	}

	/**
	 * La otra cara: el host ACTIVO conserva su autoridad. Si un peer cuela un
	 * push mientras él hospeda, el estado vivo del host gana el conflicto.
	 */
	@Test
	void theActiveHostWinsConflictsWhenARemotePushRaces() throws Exception
	{
		hostWorld = worldFor( "host" );
		writeWorld( hostWorld, "estado comun" );
		openedBy( hostWorld, "host" );
		backup( hostWorld );
		guestWorld = joinFrom( "guest" );

		// Un peer empuja por fuera mientras el host tiene el mundo vivo en RAM
		writeWorld( guestWorld, "push colado de un peer" );
		commitEverything( guestWorld, "push del peer" );
		try (Git git = Git.open( guestWorld.toFile() ))
		{
			git.push().call();
		}

		writeWorld( hostWorld, "estado vivo del host" );
		GitUtils.BackupPushResult backup = GitUtils.commitAndPush( hostWorld, false, true );

		assertTrue( backup.success(), backup.message() );
		assertEquals( "estado vivo del host", fileInBranch( gitHub, "master", "world/r.0.0.mca" ),
				"la maquina que corre el mundo manda sobre su estado actual" );
	}

	/**
	 * El 30-dic-2026: otro ordenador subio el mundo con el servidor de aqui en
	 * marcha, y la copia reescribio regiones que ese servidor tenia abiertas.
	 */
	@Test
	void aRunningWorldIsNeverRewrittenAndTheOtherCopyIsKeptAside() throws Exception
	{
		hostWorld = worldFor( "host" );
		writeWorld( hostWorld, "estado comun" );
		openedBy( hostWorld, "host" );
		Files.writeString( hostWorld.resolve( "world/r.1.1.mca" ), "region que el host no toca" );
		backup( hostWorld );
		guestWorld = joinFrom( "guest" );

		writeWorld( guestWorld, "obra del invitado" );
		Files.writeString( guestWorld.resolve( "world/r.1.1.mca" ), "otra obra del invitado" );
		commitEverything( guestWorld, "World backup 1/1 by guest" );
		pushFrom( guestWorld );

		writeWorld( hostWorld, "partida en marcha" );
		Object conflicting = fileKey( hostWorld, "world/r.0.0.mca" );
		Object untouched = fileKey( hostWorld, "world/r.1.1.mca" );
		GitUtils.BackupPushResult backup = GitUtils.commitAndPush( hostWorld, false, true );

		assertTrue( backup.success(), backup.message() );
		// Ni el contenido ni el fichero: un servidor sigue escribiendo en el que abrio
		assertEquals( "partida en marcha", Files.readString( hostWorld.resolve( "world/r.0.0.mca" ) ) );
		assertEquals( "region que el host no toca", Files.readString( hostWorld.resolve( "world/r.1.1.mca" ) ) );
		assertEquals( conflicting, fileKey( hostWorld, "world/r.0.0.mca" ) );
		assertEquals( untouched, fileKey( hostWorld, "world/r.1.1.mca" ) );
		// Los demas reciben el mundo del host entero, sin regiones de dos partidas
		assertEquals( "partida en marcha", fileInBranch( gitHub, "master", "world/r.0.0.mca" ) );
		assertEquals( "region que el host no toca", fileInBranch( gitHub, "master", "world/r.1.1.mca" ) );
		// Y lo del invitado esta entero en GitHub, y se le dice al host
		String aside = branchNames( gitHub ).stream().filter( name -> name.startsWith( "other-copy-guest-" ) ).findFirst().orElse( "" );
		assertFalse( aside.isEmpty(), "la copia del invitado debe tener su rama" );
		assertEquals( "obra del invitado", fileInBranch( gitHub, aside, "world/r.0.0.mca" ) );
		assertEquals( "otra obra del invitado", fileInBranch( gitHub, aside, "world/r.1.1.mca" ) );
		String notice = notice();
		assertNotNull( notice );
		assertTrue( notice.contains( "guest" ), notice );

		// La siguiente copia ya no tiene nada que unir
		writeWorld( hostWorld, "partida un rato despues" );
		assertTrue( GitUtils.commitAndPush( hostWorld, false, true ).success() );
		assertEquals( "partida un rato despues", fileInBranch( gitHub, "master", "world/r.0.0.mca" ) );
		assertEquals( null, notice() );
	}

	/**
	 * El host se queda sin red, otro toma el mundo con permiso y juega. Cuando la
	 * red vuelve, el primero no se pone encima: su copia queda en su rama.
	 */
	@Test
	void aHostWhoWasRelievedDoesNotOverwriteTheNewOne() throws Exception
	{
		hostWorld = worldFor( "host" );
		writeWorld( hostWorld, "estado comun" );
		openedBy( hostWorld, "host" );
		backup( hostWorld );
		guestWorld = joinFrom( "guest" );
		writeWorld( guestWorld, "partida del relevo" );
		openedBy( guestWorld, "guest" );
		commitEverything( guestWorld, "World backup 1/1 by guest" );
		pushFrom( guestWorld );

		writeWorld( hostWorld, "partida sin red" );
		GitUtils.BackupPushResult backup = GitUtils.commitAndPush( hostWorld, false, true );

		assertFalse( backup.success() );
		assertTrue( backup.message().contains( "guest" ), backup.message() );
		assertEquals( "partida del relevo", fileInBranch( gitHub, "master", "world/r.0.0.mca" ) );
		assertEquals( "partida sin red", Files.readString( hostWorld.resolve( "world/r.0.0.mca" ) ) );
		String mine = branchNames( gitHub ).stream().filter( name -> name.startsWith( "other-copy-host-" ) ).findFirst().orElse( "" );
		assertFalse( mine.isEmpty(), "su partida tiene que estar en GitHub" );
		assertEquals( "partida sin red", fileInBranch( gitHub, mine, "world/r.0.0.mca" ) );
	}

	/**
	 * Otro sube su ultima partida y suelta el mundo entre que aqui se compara y se
	 * coge. El candado es nuestro, pero el mundo del disco es el viejo.
	 */
	@Test
	void takingTheWorldDoesNotCoverTheGameThatEndedJustBefore() throws Exception
	{
		hostWorld = worldFor( "host" );
		writeWorld( hostWorld, "estado comun" );
		openedBy( hostWorld, null );
		backup( hostWorld );
		guestWorld = joinFrom( "guest" );
		writeWorld( guestWorld, "ultima sesion del invitado" );
		commitEverything( guestWorld, "World backup 1/1 by guest" );
		openedBy( guestWorld, "host" );
		commitEverything( guestWorld, "Endershare: host is hosting" );
		pushFrom( guestWorld );

		writeWorld( hostWorld, "partida sobre el mundo viejo" );
		GitUtils.BackupPushResult backup = GitUtils.commitAndPush( hostWorld, false, true );

		assertFalse( backup.success() );
		assertEquals( "ultima sesion del invitado", fileInBranch( gitHub, "master", "world/r.0.0.mca" ) );
		assertEquals( "partida sobre el mundo viejo", fileInBranch( gitHub, ownCopy(), "world/r.0.0.mca" ) );
		// Y alinearse, que es lo que hace el arranque con el candado ya cogido, trae la buena
		assertTrue( GitUtils.alignWithRemote( hostWorld ).ready() );
		assertEquals( "ultima sesion del invitado", Files.readString( hostWorld.resolve( "world/r.0.0.mca" ) ) );
	}

	/** Quien ya solto el mundo no lo pisa al cerrar la aplicacion horas despues. */
	@Test
	void aWorldThatIsNobodysIsNotCovered() throws Exception
	{
		hostWorld = worldFor( "host" );
		writeWorld( hostWorld, "estado comun" );
		openedBy( hostWorld, null );
		backup( hostWorld );
		guestWorld = joinFrom( "guest" );
		writeWorld( guestWorld, "tres horas del invitado" );
		commitEverything( guestWorld, "World backup 1/1 by guest" );
		pushFrom( guestWorld );

		Files.writeString( hostWorld.resolve( "world/mod.toml" ), "opcion=2" );
		assertFalse( GitUtils.commitAndPush( hostWorld, true, true ).success() );

		assertEquals( "tres horas del invitado", fileInBranch( gitHub, "master", "world/r.0.0.mca" ) );
		assertEquals( "opcion=2", fileInBranch( gitHub, ownCopy(), "world/mod.toml" ) );
		assertNotNull( notice() );
	}

	/** El disco de una carpeta a medias mezcla dos partidas: ni siquiera el host la sube. */
	@Test
	void aFolderLeftHalfwayIsNeverCopiedAsIfItWereAWorld() throws Exception
	{
		hostWorld = worldFor( "host" );
		writeWorld( hostWorld, "estado comun" );
		openedBy( hostWorld, "host" );
		backup( hostWorld );
		guestWorld = joinFrom( "guest" );
		writeWorld( guestWorld, "obra del invitado" );
		commitEverything( guestWorld, "World backup 1/1 by guest" );
		pushFrom( guestWorld );
		writeWorld( hostWorld, "partida del host" );
		commitEverything( hostWorld, "World backup 1/1 by host" );
		stopHalfwayThroughARebase( hostWorld );

		GitUtils.BackupPushResult backup = GitUtils.commitAndPush( hostWorld, false, true );

		assertFalse( backup.success() );
		assertEquals( "obra del invitado", fileInBranch( gitHub, "master", "world/r.0.0.mca" ) );
		GitUtils.AlignmentResult aligned = GitUtils.alignWithRemote( hostWorld );
		assertTrue( aligned.ready(), aligned.message() );
		assertEquals( "partida del host", fileInBranch( hostWorld, aligned.snapshotBranch() + "~1", "world/r.0.0.mca" ) );
	}

	/** Con HEAD bloqueado no se puede volver a la rama, y entonces no se borra lo unico que dice cual era. */
	@Test
	void aFolderThatCannotBeRepairedYetIsLeftAsItWas() throws Exception
	{
		hostWorld = worldFor( "host" );
		writeWorld( hostWorld, "estado comun" );
		backup( hostWorld );
		guestWorld = joinFrom( "guest" );
		writeWorld( hostWorld, "mundo confirmado" );
		backup( hostWorld );
		writeWorld( guestWorld, "obra sin subir" );
		commitEverything( guestWorld, "World backup 1/1 by guest" );
		stopHalfwayThroughARebase( guestWorld );
		Path lock = Files.createFile( guestWorld.resolve( ".git/HEAD.lock" ) );

		assertFalse( GitUtils.alignWithRemote( guestWorld ).ready() );
		assertTrue( Files.exists( guestWorld.resolve( ".git/rebase-merge/head-name" ) ) );

		// Pasado un rato es un cerrojo abandonado, y se sigue
		Files.setLastModifiedTime( lock, java.nio.file.attribute.FileTime.from( java.time.Instant.now().minusSeconds( 3600 ) ) );
		assertTrue( GitUtils.alignWithRemote( guestWorld ).ready() );
		assertEquals( "mundo confirmado", Files.readString( guestWorld.resolve( "world/r.0.0.mca" ) ) );
	}

	/** Si la copia ajena no se puede guardar aparte, tampoco se pasa por encima de ella. */
	@Test
	void theOtherCopyIsNotCoveredUntilItIsSafe() throws Exception
	{
		hostWorld = worldFor( "host" );
		writeWorld( hostWorld, "estado comun" );
		openedBy( hostWorld, "host" );
		backup( hostWorld );
		guestWorld = joinFrom( "guest" );
		writeWorld( guestWorld, "obra del invitado" );
		commitEverything( guestWorld, "World backup 1/1 by guest" );
		pushFrom( guestWorld );
		// Un «GitHub» que en este momento no admite ramas nuevas
		org.junit.jupiter.api.Assumptions.assumeTrue( gitHub.resolve( "refs/heads" ).toFile().setWritable( false ) );
		try
		{
			writeWorld( hostWorld, "partida en marcha" );
			GitUtils.BackupPushResult backup = GitUtils.commitAndPush( hostWorld, false, true );
			assertFalse( backup.success() );
			assertEquals( "obra del invitado", fileInBranch( gitHub, "master", "world/r.0.0.mca" ) );
			assertEquals( "partida en marcha", Files.readString( hostWorld.resolve( "world/r.0.0.mca" ) ) );
		}
		finally
		{
			gitHub.resolve( "refs/heads" ).toFile().setWritable( true );
		}
		assertTrue( GitUtils.commitAndPush( hostWorld, false, true ).success() );
		assertEquals( "partida en marcha", fileInBranch( gitHub, "master", "world/r.0.0.mca" ) );
	}

	/** Una copia que no llego por la red y, antes de reintentarla, otro que sube la suya. */
	@Test
	void theActiveHostKeepsCopyingEvenIfItsHistoryForked() throws Exception
	{
		hostWorld = worldFor( "host" );
		writeWorld( hostWorld, "estado comun" );
		openedBy( hostWorld, "host" );
		backup( hostWorld );
		guestWorld = joinFrom( "guest" );
		writeWorld( hostWorld, "copia que no llego" );
		commitEverything( hostWorld, "World backup 1/1 by host" );
		writeWorld( guestWorld, "obra del invitado" );
		commitEverything( guestWorld, "World backup 1/1 by guest" );
		pushFrom( guestWorld );
		assertEquals( GitUtils.SyncState.DIVERGED, GitUtils.syncState( hostWorld ) );

		writeWorld( hostWorld, "partida en marcha" );
		GitUtils.BackupPushResult backup = GitUtils.commitAndPush( hostWorld, false, true );

		assertTrue( backup.success(), backup.message() );
		assertEquals( "partida en marcha", fileInBranch( gitHub, "master", "world/r.0.0.mca" ) );
		assertNotNull( notice() );
	}

	/**
	 * Asi deja la carpeta una version vieja si se cierra a la fuerza mientras
	 * guarda: con un rebase a medias, HEAD suelto y a veces el cerrojo puesto.
	 */
	@Test
	void aFolderLeftHalfwayThroughAnOldBackupRecoversKeepingEverything() throws Exception
	{
		hostWorld = worldFor( "host" );
		writeWorld( hostWorld, "estado comun" );
		backup( hostWorld );
		guestWorld = joinFrom( "guest" );
		writeWorld( hostWorld, "mundo confirmado" );
		backup( hostWorld );
		writeWorld( guestWorld, "obra sin subir" );
		commitEverything( guestWorld, "World backup 1/1 by guest" );
		stopHalfwayThroughARebase( guestWorld );
		Files.writeString( guestWorld.resolve( "world/level.dat" ), "lo ultimo del disco" );
		Path lock = Files.createFile( guestWorld.resolve( ".git/index.lock" ) );
		Files.setLastModifiedTime( lock, java.nio.file.attribute.FileTime.from( java.time.Instant.now().minusSeconds( 3600 ) ) );

		GitUtils.AlignmentResult aligned = GitUtils.alignWithRemote( guestWorld );

		assertTrue( aligned.ready(), aligned.message() );
		assertEquals( "mundo confirmado", Files.readString( guestWorld.resolve( "world/r.0.0.mca" ) ) );
		assertEquals( GitUtils.SyncState.UP_TO_DATE, GitUtils.syncState( guestWorld ) );
		try (Git git = Git.open( guestWorld.toFile() ))
		{
			assertEquals( org.eclipse.jgit.lib.RepositoryState.SAFE, git.getRepository().getRepositoryState() );
			assertEquals( "master", git.getRepository().getBranch() );
		}
		String snapshot = branchNames( guestWorld ).stream().filter( name -> name.startsWith( "endershare-local-snapshot-" ) )
				.findFirst().orElse( "" );
		assertFalse( snapshot.isEmpty() );
		assertEquals( "lo ultimo del disco", fileInBranch( guestWorld, snapshot, "world/level.dat" ) );
		// El commit que no llego a subir sigue siendo el padre de esa rama
		assertEquals( "obra sin subir", fileInBranch( guestWorld, snapshot + "~1", "world/r.0.0.mca" ) );
	}

	/**
	 * Backstop del incidente: aunque un llamador futuro salte la alineación,
	 * un respaldo sin autoridad y por detrás ni siquiera commitea.
	 */
	@Test
	void aBackupWithoutAuthorityRefusesToCommitBehindTheRemote() throws Exception
	{
		hostWorld = worldFor( "host" );
		writeWorld( hostWorld, "v1" );
		backup( hostWorld );
		guestWorld = joinFrom( "guest" );
		writeWorld( hostWorld, "v2" );
		backup( hostWorld );

		writeWorld( guestWorld, "cambios rancios" );
		int commitsBefore = commitCount( guestWorld );

		GitUtils.BackupPushResult result = GitUtils.commitAndPush( guestWorld, false );

		assertFalse( result.success(), "por detras y sin autoridad no hay nada que respaldar" );
		assertEquals( commitsBefore, commitCount( guestWorld ),
				"no debe crear el commit que hace irreversible la divergencia" );
		assertEquals( "v2", fileInBranch( gitHub, "master", "world/r.0.0.mca" ),
				"GitHub conserva el mundo confirmado" );
	}

	// ---- Utilidades --------------------------------------------------------

	/** Una carpeta de servidor ya enlazada al "GitHub" de la prueba. */
	private Path worldFor( String name ) throws Exception
	{
		Path world = temporaryDirectory.resolve( name );
		Files.createDirectories( world.resolve( "world" ) );
		Git.init().setDirectory( world.toFile() ).call().close();
		try (Git git = Git.open( world.toFile() ))
		{
			StoredConfig config = git.getRepository().getConfig();
			config.setString( "remote", "origin", "url", gitHub.toUri().toString() );
			config.setString( "remote", "origin", "fetch", "+refs/heads/*:refs/remotes/origin/*" );
			config.setString( "user", null, "name", name );
			config.setString( "user", null, "email", name + "@example.test" );
			config.save();
		}
		GitUtils.ensureBackupIgnoreFile( world );
		GitUtils.protectMachineLocalFiles( world );
		return world;
	}

	/** Lo que hace un invitado al unirse: clonar el mundo confirmado. */
	private Path joinFrom( String name ) throws Exception
	{
		Path world = temporaryDirectory.resolve( name );
		Git.cloneRepository().setURI( gitHub.toUri().toString() ).setDirectory( world.toFile() ).call().close();
		try (Git git = Git.open( world.toFile() ))
		{
			StoredConfig config = git.getRepository().getConfig();
			config.setString( "user", null, "name", name );
			config.setString( "user", null, "email", name + "@example.test" );
			config.save();
		}
		GitUtils.ensureBackupIgnoreFile( world );
		GitUtils.protectMachineLocalFiles( world );
		return world;
	}

	private void writeWorld( Path world, String content ) throws Exception
	{
		Files.createDirectories( world.resolve( "world" ) );
		Files.writeString( world.resolve( "world/r.0.0.mca" ), content );
	}

	private void backup( Path world ) throws Exception
	{
		GitUtils.BackupPushResult result = GitUtils.commitAndPush( world, false );
		assertTrue( result.success(), result.message() );
	}

	private void commitEverything( Path world, String message ) throws Exception
	{
		try (Git git = Git.open( world.toFile() ))
		{
			git.add().addFilepattern( "." ).call();
			git.add().addFilepattern( "." ).setUpdate( true ).call();
			git.commit().setMessage( message ).call();
		}
	}

	/** Lo que se le esta diciendo al host de la copia de otro, y se da por leido. */
	private static String notice()
	{
		app.WorldHealth health = app.WorldHealth.current();
		String result = health.lines().stream().filter( line -> line.kind() == app.WorldHealth.Kind.OTHER_COPY
				|| line.kind() == app.WorldHealth.Kind.NOT_THE_HOST ).map( app.WorldHealth.Line::what ).findFirst().orElse( null );
		health.settle( app.WorldHealth.Kind.OTHER_COPY );
		health.settle( app.WorldHealth.Kind.NOT_THE_HOST );
		return result;
	}

	/** Lo que GitHub sabe de quien tiene abierto el mundo; {@code null}, nadie. */
	private static void openedBy( Path world, String nickname ) throws Exception
	{
		Files.writeString( world.resolve( HostLock.LOCK_FILE_PATH ), nickname == null ? "{\"host\":null}" : "{\"host\":\"" + nickname + "\"}" );
	}

	private static void stopHalfwayThroughARebase( Path world ) throws Exception
	{
		try (Git git = Git.open( world.toFile() ))
		{
			git.fetch().call();
			git.rebase().setUpstream( "refs/remotes/origin/master" ).call();
			assertTrue( git.getRepository().getRepositoryState().isRebasing(), "la prueba necesita un rebase a medias" );
		}
	}

	/** La rama de GitHub donde ha quedado la copia de este ordenador. */
	private String ownCopy() throws Exception
	{
		return branchNames( gitHub ).stream().filter( name -> name.startsWith( "other-copy-host-" ) ).findFirst().orElseThrow();
	}

	private void pushFrom( Path world ) throws Exception
	{
		try (Git git = Git.open( world.toFile() ))
		{
			git.push().call();
		}
	}

	/** El fichero en si, no su contenido: cambia si alguien lo borra y escribe otro. */
	private static Object fileKey( Path world, String file ) throws Exception
	{
		return Files.readAttributes( world.resolve( file ), java.nio.file.attribute.BasicFileAttributes.class ).fileKey();
	}

	private boolean isCleanTree( Path world ) throws Exception
	{
		try (Git git = Git.open( world.toFile() ))
		{
			return git.status().call().isClean();
		}
	}

	private int commitCount( Path world ) throws Exception
	{
		try (Git git = Git.open( world.toFile() ))
		{
			int commits = 0;
			for( var ignored : git.log().call() )
				commits++;
			return commits;
		}
	}

	private List<String> branchNames( Path world ) throws Exception
	{
		try (Git git = Git.open( world.toFile() ))
		{
			return git.branchList().call().stream()
					.map( branch -> branch.getName().replace( "refs/heads/", "" ) )
					.toList();
		}
	}

	private String fileInBranch( Path world, String branch, String file ) throws Exception
	{
		try (Git git = Git.open( world.toFile() ))
		{
			var repo = git.getRepository();
			var commit = repo.resolve( branch );
			try (var walk = new org.eclipse.jgit.revwalk.RevWalk( repo ))
			{
				var tree = walk.parseCommit( commit ).getTree();
				try (var treeWalk = org.eclipse.jgit.treewalk.TreeWalk.forPath( repo, file, tree ))
				{
					assertNotNull( treeWalk, "el fichero deberia estar en la rama de snapshot" );
					return new String( repo.open( treeWalk.getObjectId( 0 ) ).getBytes() );
				}
			}
		}
	}
}
