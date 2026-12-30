package app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import app.WorldHealth.Kind;
import app.WorldHealth.Remedy;
import app.WorldHealth.Severity;

class WorldHealthTest
{
	private final List<String> onTheDesktop = new ArrayList<>();
	private Instant now = Instant.parse( "2026-12-30T14:35:00Z" );
	private final WorldHealth health = new WorldHealth( () -> now );

	@BeforeEach
	void listenToTheDesktop()
	{
		Notifier.setBackendForTests( ( title, message ) -> onTheDesktop.add( message ) );
		health.worldOpened();
	}

	@AfterEach
	void backToTheRealDesktop()
	{
		Notifier.setBackendForTests( null );
	}

	private void minutesLater( int minutes )
	{
		now = now.plus( Duration.ofMinutes( minutes ) );
	}

	@Test
	void aCopyThatFailsIsSaidAndGoesAwayWhenOneGetsThrough()
	{
		assertTrue( health.lines().isEmpty() );
		minutesLater( 10 );
		health.copyFailed( Failure.GITHUB_DOWN );

		WorldHealth.Line line = health.lines().get( 0 );
		assertEquals( Severity.WARNING, line.severity() );
		assertEquals( Remedy.RETRY_COPY, line.remedy() );
		assertTrue( line.what().startsWith( "GitHub is not answering" ), line.what() );
		assertTrue( line.what().contains( "safe on this computer" ), line.what() );
		assertTrue( onTheDesktop.isEmpty(), "un tropiezo no interrumpe la partida" );

		health.copied();
		assertTrue( health.lines().isEmpty() );
	}

	@Test
	void halfAnHourWithoutACopyIsSeriousAndReachesTheDesktopOnce()
	{
		for( int attempt = 0; attempt < 6; attempt++ )
		{
			minutesLater( 10 );
			health.copyFailed( Failure.NO_NETWORK );
		}
		assertEquals( Severity.SERIOUS, health.lines().get( 0 ).severity() );
		assertEquals( 1, onTheDesktop.size() );

		// Arreglado y vuelto a romper es otro problema, y se vuelve a avisar
		health.copied();
		minutesLater( 40 );
		health.copyFailed( Failure.NO_NETWORK );
		assertEquals( 2, onTheDesktop.size() );
	}

	@Test
	void whatNeedsAPersonDoesNotWaitHalfAnHour()
	{
		health.copyFailed( Failure.SESSION_EXPIRED );
		assertEquals( Severity.SERIOUS, health.lines().get( 0 ).severity() );
		assertEquals( Remedy.SIGN_IN, health.lines().get( 0 ).remedy() );
		assertFalse( health.lines().get( 0 ).what().contains( "tried again" ), "no se arregla solo: no se promete" );
		assertEquals( 1, onTheDesktop.size() );
	}

	/** Dos avisos a la vez no pueden decir uno que se pierde y otro que esta a salvo. */
	@Test
	void nothingIsCalledSafeWhileFilesChangeBelow()
	{
		health.copyFailed( Failure.SESSION_EXPIRED );
		assertTrue( health.lines().get( 0 ).what().contains( "safe on this computer" ), health.lines().toString() );
		health.raise( Kind.CHANGED_BELOW, Severity.SERIOUS, Remedy.STOP_WORLD, () -> "cambiados" );
		assertTrue( health.lines().stream().noneMatch( line -> line.what().contains( "safe on this computer" ) ), health.lines().toString() );
	}

	@Test
	void anotherWorldStartsWithoutTheNoticesOfTheLastOne()
	{
		health.copyFailed( Failure.SESSION_EXPIRED );
		health.raise( Kind.NOT_THE_HOST, Severity.SERIOUS, Remedy.STOP_WORLD, () -> "de otro" );
		health.otherWorld();
		assertTrue( health.lines().isEmpty(), health.lines().toString() );
	}

	@Test
	void whatDoesNotFitSaysWhichFile()
	{
		health.copyFailed( Failure.DOES_NOT_FIT, "world/mapa.zip pasa de 100 MiB." );
		assertTrue( health.lines().get( 0 ).what().startsWith( "world/mapa.zip pasa de 100 MiB." ), health.lines().get( 0 ).what() );
		assertEquals( Severity.SERIOUS, health.lines().get( 0 ).severity() );
	}

	@Test
	void whatCanBeLostGoesFirstAndANewGameStartsClean()
	{
		health.raise( Kind.OTHER_COPY, Severity.NOTICE, Remedy.UNDERSTOOD, () -> "otra copia" );
		health.copyFailed( Failure.GITHUB_DOWN );
		health.raise( Kind.CHANGED_BELOW, Severity.SERIOUS, Remedy.STOP_WORLD, () -> "ficheros cambiados" );
		assertEquals( List.of( Kind.CHANGED_BELOW, Kind.COPY, Kind.OTHER_COPY ),
				health.lines().stream().map( WorldHealth.Line::kind ).toList() );

		health.settle( Kind.OTHER_COPY );
		assertEquals( 2, health.lines().size() );
		health.worldOpened();
		assertTrue( health.lines().isEmpty() );
	}

	@Test
	void whoeverPaintsHearsAboutEveryChange()
	{
		int[] heard = new int[1];
		health.listen( () -> heard[0]++ );
		health.copyFailed( Failure.UNKNOWN );
		health.copied();
		health.settle( Kind.LITTLE_SPACE );
		assertEquals( 2, heard[0], "quitar lo que no estaba no es un cambio" );
	}
}
