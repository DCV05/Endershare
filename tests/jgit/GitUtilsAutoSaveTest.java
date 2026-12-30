package jgit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedWriter;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import minecraftServerManagement.ForgeUtils;
import view.MainFrame;

class GitUtilsAutoSaveTest
{
	@TempDir
	Path temporaryDirectory;

	private StringWriter capturedCommands;
	private long originalTimeout;

	/** A live "server" that only needs to look alive and swallow streams. */
	private static final class FakeServerProcess extends Process
	{
		@Override
		public OutputStream getOutputStream()
		{
			return OutputStream.nullOutputStream();
		}
		@Override
		public InputStream getInputStream()
		{
			return new ByteArrayInputStream( new byte[0] );
		}
		@Override
		public InputStream getErrorStream()
		{
			return new ByteArrayInputStream( new byte[0] );
		}
		@Override
		public int waitFor()
		{
			return 0;
		}
		@Override
		public int exitValue()
		{
			throw new IllegalThreadStateException( "still running" );
		}
		@Override
		public void destroy()
		{
		}
		@Override
		public boolean isAlive()
		{
			return true;
		}
	}

	@BeforeEach
	void configureFakeServer() throws Exception
	{
		System.setProperty( "endershare.dataDirectory", temporaryDirectory.resolve( "data" ).toString() );
		assertTrue( TokenStore.saveUserData( "hoster", "hoster@example.test", "test-token" ) );
		app.Notifier.setBackendForTests( ( title, message ) ->
		{
		} );
		capturedCommands = new StringWriter();
		originalTimeout = GitUtils.saveConfirmationTimeoutSeconds;
		MainFrame.serverProcess = new FakeServerProcess();
		MainFrame.serverWriter = new BufferedWriter( capturedCommands );
		MainFrame.serverOpenedDirectory = Files.createDirectories( temporaryDirectory.resolve( "server" ) ).toFile();
	}

	@AfterEach
	void clearFakeServer()
	{
		GitUtils.saveConfirmationTimeoutSeconds = originalTimeout;
		GitUtils.serverAutoSaveIsActive = false;
		app.Notifier.setBackendForTests( null );
		MainFrame.serverProcess = null;
		MainFrame.serverWriter = null;
		MainFrame.serverOpenedDirectory = null;
		TokenStore.invalidateSession();
		System.clearProperty( "endershare.dataDirectory" );
	}

	@Test
	void liveSaveWaitsForTheConfirmationAndAlwaysReenablesSaving() throws Exception
	{
		GitUtils.saveConfirmationTimeoutSeconds = 10;
		CountDownLatch finished = new CountDownLatch( 1 );
		Thread saver = new Thread( () ->
		{
			GitUtils.performLiveSave();
			finished.countDown();
		} );
		saver.start();

		// El guardado debe estar bloqueado esperando la confirmacion de la consola
		Thread.sleep( 300 );
		assertTrue( capturedCommands.toString().contains( "/save-all flush" ) );
		assertFalse( finished.await( 200, TimeUnit.MILLISECONDS ) );

		ForgeUtils.noteConsoleLine( "[Server thread/INFO] [minecraft/MinecraftServer]: Saved the game" );
		assertTrue( finished.await( 10, TimeUnit.SECONDS ) );

		String commands = capturedCommands.toString();
		int saveOff = commands.indexOf( "/save-off" );
		int flush = commands.indexOf( "/save-all flush" );
		int saveOn = commands.indexOf( "/save-on" );
		assertTrue( saveOff >= 0 && flush > saveOff && saveOn > flush,
				"Expected /save-off -> /save-all flush -> /save-on in order, got: " + commands );
	}

	@Test
	void liveSaveReenablesSavingWhenTheConfirmationNeverArrives()
	{
		GitUtils.saveConfirmationTimeoutSeconds = 1;
		GitUtils.performLiveSave();

		String commands = capturedCommands.toString();
		assertTrue( commands.contains( "/save-on" ),
				"Saving must be re-enabled even when the flush confirmation times out: " + commands );
		// Sin confirmacion no hay commit: no se anuncia el backup a los jugadores
		assertFalse( commands.contains( "/say" ) );
	}

	/** El 30-dic-2026 una copia fallo y la pantalla siguio en «Al dia». */
	@Test
	void aCopyThatDoesNotGoThroughIsTold()
	{
		app.WorldHealth.current().worldOpened();
		GitUtils.saveConfirmationTimeoutSeconds = 1;
		assertFalse( GitUtils.performLiveSave() );

		assertTrue( app.WorldHealth.current().copies().failing() );
		assertTrue( app.WorldHealth.current().lines().get( 0 ).what().contains( app.Failure.MINECRAFT_SILENT.what() ) );
		app.WorldHealth.current().worldOpened();
	}

	/** Un error que no es Exception mataba el hilo de las copias y nadie se enteraba. */
	@Test
	void nothingThatFailsStopsTheFollowingCopies() throws Exception
	{
		int before = GitUtils.autoSaveSecondsInterval;
		GitUtils.autoSaveSecondsInterval = 1;
		GitUtils.saveConfirmationTimeoutSeconds = 1;
		MainFrame.serverIsOn = true;
		// Una consola que revienta en cada orden, con un Error
		int[] attempts = new int[1];
		MainFrame.serverWriter = new BufferedWriter( new StringWriter() )
		{
			@Override
			public void write( String text )
			{
				attempts[0]++;
				throw new StackOverflowError( "de prueba" );
			}
		};
		try
		{
			GitUtils.activeAutoSave();
			for( int tries = 0; tries < 80 && attempts[0] < 4; tries++ )
				Thread.sleep( 100 );
			assertTrue( attempts[0] >= 4, "tras el primer fallo tiene que volver a intentarlo: " + attempts[0] );
			assertTrue( GitUtils.serverAutoSaveIsActive );
			assertTrue( app.WorldHealth.current().copies().failing() );
			assertTrue( app.WorldHealth.current().copies().next() != null );
		}
		finally
		{
			GitUtils.stopAutoSaveAndWait();
			GitUtils.autoSaveSecondsInterval = before;
			MainFrame.serverIsOn = false;
			app.WorldHealth.current().worldOpened();
		}
		assertFalse( GitUtils.serverAutoSaveIsActive );
	}

	@Test
	void copyNowDoesNotWaitForItsTurn() throws Exception
	{
		int before = GitUtils.autoSaveSecondsInterval;
		GitUtils.autoSaveSecondsInterval = 3600;
		GitUtils.saveConfirmationTimeoutSeconds = 1;
		MainFrame.serverIsOn = true;
		try
		{
			GitUtils.activeAutoSave();
			Thread.sleep( 300 );
			assertFalse( capturedCommands.toString().contains( "/save-all flush" ) );
			GitUtils.copyNow();
			for( int tries = 0; tries < 50 && !capturedCommands.toString().contains( "/save-all flush" ); tries++ )
				Thread.sleep( 100 );
			assertTrue( capturedCommands.toString().contains( "/save-all flush" ) );
		}
		finally
		{
			GitUtils.stopAutoSaveAndWait();
			GitUtils.autoSaveSecondsInterval = before;
			MainFrame.serverIsOn = false;
			app.WorldHealth.current().worldOpened();
		}
	}

	/** Con los ficheros cambiados por debajo, copiar subiria una mezcla de dos partidas. */
	@Test
	void aWorldChangedBelowIsToldAndNotCopied() throws Exception
	{
		java.nio.file.Path server = MainFrame.serverOpenedDirectory.toPath();
		java.nio.file.Path region = Files.createDirectories( server.resolve( "world/region" ) ).resolve( "r.0.0.mca" );
		Files.writeString( server.resolve( "world/level.dat" ), "level" );
		Files.writeString( region, "abierto por el servidor" );
		app.WorldFileGuard.remember( server );
		Files.move( Files.writeString( server.resolve( "otro" ), "llegado de fuera" ), region, java.nio.file.StandardCopyOption.REPLACE_EXISTING );
		try
		{
			assertFalse( GitUtils.performLiveSave() );
			assertTrue( app.WorldHealth.current().has( app.WorldHealth.Kind.CHANGED_BELOW ) );
			assertFalse( capturedCommands.toString().contains( "/save-all flush" ) );
		}
		finally
		{
			app.WorldFileGuard.forget();
			app.WorldHealth.current().worldOpened();
		}
	}

	/** Pulsar «parar» corta la espera del guardado: no es un fallo que contar. */
	@Test
	void stoppingInTheMiddleOfACopyLeavesNoNotice() throws Exception
	{
		int before = GitUtils.autoSaveSecondsInterval;
		GitUtils.autoSaveSecondsInterval = 3600;
		GitUtils.saveConfirmationTimeoutSeconds = 30;
		MainFrame.serverIsOn = true;
		app.WorldHealth.current().worldOpened();
		try
		{
			GitUtils.activeAutoSave();
			Thread.sleep( 200 );
			GitUtils.copyNow();
			for( int tries = 0; tries < 50 && !capturedCommands.toString().contains( "/save-all flush" ); tries++ )
				Thread.sleep( 100 );
			GitUtils.stopAutoSaveAndWait();
			assertFalse( app.WorldHealth.current().copies().failing() );
			assertTrue( capturedCommands.toString().contains( "/save-on" ) );
		}
		finally
		{
			GitUtils.stopAutoSaveAndWait();
			GitUtils.autoSaveSecondsInterval = before;
			MainFrame.serverIsOn = false;
			app.WorldHealth.current().worldOpened();
		}
	}

	/** Falla la ultima automatica, se para, y la copia de parada si entra: el aviso ya no dice nada. */
	@Test
	void anyCopyThatGetsThroughTakesTheNoticeAway() throws Exception
	{
		java.nio.file.Path remote = temporaryDirectory.resolve( "github.git" );
		org.eclipse.jgit.api.Git.init().setBare( true ).setDirectory( remote.toFile() ).call().close();
		java.nio.file.Path server = MainFrame.serverOpenedDirectory.toPath();
		Files.createDirectories( server.resolve( "world" ) );
		Files.writeString( server.resolve( "world/level.dat" ), "level" );
		assertTrue( GitUtils.createRepoInPath( server ) );
		assertTrue( GitUtils.linkLocalRepoToExternal( remote.toUri().toString(), "unused", server ) );
		app.WorldHealth.current().copyFailed( app.Failure.GITHUB_DOWN );
		app.WorldHealth.current().raise( app.WorldHealth.Kind.NOT_THE_HOST, app.WorldHealth.Severity.SERIOUS, app.WorldHealth.Remedy.STOP_WORLD, () -> "de otro" );

		Files.writeString( server.resolve( "world/level.dat" ), "level 2" );
		assertTrue( GitUtils.commitAndPush( server, true, true ).success() );

		assertTrue( app.WorldHealth.current().lines().isEmpty(), app.WorldHealth.current().lines().toString() );
	}

	/** Al parar, lo que otro cambio por debajo vuelve a la ultima copia en vez de subirse encima. */
	@Test
	void filesChangedBelowGoBackToTheLastCopyWhenStopping() throws Exception
	{
		java.nio.file.Path server = MainFrame.serverOpenedDirectory.toPath();
		java.nio.file.Path region = Files.createDirectories( server.resolve( "world/region" ) ).resolve( "r.0.0.mca" );
		Files.writeString( server.resolve( "world/level.dat" ), "level" );
		Files.writeString( region, "la ultima copia buena" );
		assertTrue( GitUtils.createRepoInPath( server ) );
		try (org.eclipse.jgit.api.Git git = org.eclipse.jgit.api.Git.open( server.toFile() ))
		{
			git.add().addFilepattern( "." ).call();
			git.commit().setMessage( "World backup 1/1" ).setAuthor( "h", "h@x" ).setCommitter( "h", "h@x" ).call();
		}
		app.WorldFileGuard.remember( server );
		Files.move( Files.writeString( server.resolve( "otro" ), "llegado de fuera" ), region, java.nio.file.StandardCopyOption.REPLACE_EXISTING );
		try
		{
			// Sin sitio donde guardar los de fuera no se pierden ni se suben: se queda el aviso
			java.nio.file.Path aside = Files.createDirectories( temporaryDirectory.resolve( "data" ) ).resolve( "changed-files" );
			Files.writeString( aside, "aqui no se puede crear una carpeta" );
			assertTrue( GitUtils.settleChangedFiles( server ) != null );
			assertFalse( GitUtils.commitAndPush( server, true, true ).success() );
			assertTrue( app.WorldHealth.current().has( app.WorldHealth.Kind.CHANGED_BELOW ) );
			assertTrue( "llegado de fuera".equals( Files.readString( region ) ) );
			// Se cierra la aplicacion y se reabre: ya no hay memoria de que ficheros eran
			app.WorldFileGuard.forget();
			assertFalse( GitUtils.commitAndPush( server, false, true ).success() );
			assertFalse( GitUtils.alignWithRemote( server ).ready() );
			Files.delete( aside );

			assertTrue( GitUtils.settleChangedFiles( server ) == null );
			assertFalse( app.WorldHealth.current().has( app.WorldHealth.Kind.CHANGED_BELOW ) );
			assertTrue( "la ultima copia buena".equals( Files.readString( region ) ) );
			try (java.util.stream.Stream<java.nio.file.Path> kept = Files.walk( temporaryDirectory.resolve( "data/changed-files" ) ))
			{
				assertTrue( kept.anyMatch( file -> file.endsWith( "world/region/r.0.0.mca" ) ), "lo de fuera se guarda aparte" );
			}
		}
		finally
		{
			app.WorldFileGuard.forget();
		}
	}

	@Test
	void flushConfirmationOnlyReactsToTheSavedTheGameLine() throws Exception
	{
		CountDownLatch result = new CountDownLatch( 1 );
		boolean[] flushed = new boolean[1];
		Thread waiter = new Thread( () ->
		{
			flushed[0] = ForgeUtils.flushWorldToDisk( MainFrame.serverProcess, MainFrame.serverWriter, 10 );
			result.countDown();
		} );
		waiter.start();

		Thread.sleep( 200 );
		ForgeUtils.noteConsoleLine( "[Server thread/INFO]: Player joined the game" );
		assertFalse( result.await( 200, TimeUnit.MILLISECONDS ) );

		ForgeUtils.noteConsoleLine( "[Server thread/INFO]: Saved the game" );
		assertTrue( result.await( 10, TimeUnit.SECONDS ) );
		assertTrue( flushed[0] );
	}

	@Test
	void changingTheIntervalKeepsTheRestOfTheFile() throws Exception
	{
		// Abrir el fichero para escribir antes de leerlo lo vaciaba, y con el se
		// perdia el nombre de la red: de un dia para otro nadie se encontraba
		int before = GitUtils.autoSaveSecondsInterval;
		try
		{
			ForgeUtils.setNetworkNameChecked( "friends-vpn" );
			GitUtils.setAutoSaveInterval( 30 * 60 );
			assertTrue( "friends-vpn".equals( ForgeUtils.getNetworkName() ) );
			assertTrue( GitUtils.getSavedAutoSaveInteval() == 30 * 60 );
		}
		finally
		{
			GitUtils.autoSaveSecondsInterval = before;
		}
	}
}
