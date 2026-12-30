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
