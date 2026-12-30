package app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import jgit.HostLock;

class WorldStatusScannerTest
{

	private static HostLock.Status hostedBy( String nickname )
	{
		return new HostLock.Status( true, false, false, true, nickname, Instant.now(), "sha",
				new HostLock.HostDetails( "farm.ply.gg:123", 2, 4, "1.19" ), List.of() );
	}

	private static HostLock.Status free()
	{
		return free( List.of() );
	}

	private static HostLock.Status free( List<HostLock.WantToPlay> wants )
	{
		return new HostLock.Status( false, false, false, false, null, null, null, HostLock.HostDetails.empty(), wants );
	}

	@Test
	void refreshesOneWorldPerTickSoApiCallsStayStaggered()
	{
		List<String> worlds = List.of( "a/uno", "b/dos", "c/tres" );
		AtomicInteger reads = new AtomicInteger();
		WorldStatusScanner scanner = new WorldStatusScanner( () -> worlds, repo ->
		{
			reads.incrementAndGet();
			return free();
		}, null );

		scanner.tick();
		assertEquals( 1, reads.get() );
		scanner.tick();
		scanner.tick();
		assertEquals( 3, reads.get() );
		assertEquals( 3, scanner.snapshot().size() );

		// Con las tres fotos frescas, el siguiente tick no gasta llamada alguna
		scanner.tick();
		assertEquals( 3, reads.get() );
	}

	@Test
	void exposesWhoHostsEachWorldAndNotifiesTheListener()
	{
		List<WorldStatusScanner.WorldStatus> notified = new ArrayList<>();
		WorldStatusScanner scanner = new WorldStatusScanner( () -> List.of( "DCV05/farmland_mc" ),
				repo -> hostedBy( "Vikkavv" ), notified::add );

		scanner.tick();

		WorldStatusScanner.WorldStatus status = scanner.statusOf( "DCV05/farmland_mc" ).orElseThrow();
		assertTrue( status.hosted() );
		assertEquals( "Vikkavv", status.hostNickname() );
		// La foto arrastra los detalles publicados por el host en el lease
		assertEquals( "farm.ply.gg:123", status.details().tunnelAddress() );
		assertEquals( 2, status.details().onlinePlayers() );
		assertEquals( "1.19", status.details().minecraftVersion() );
		assertEquals( 1, notified.size() );
	}

	@Test
	void staleLeaseCountsAsNotHosted()
	{
		WorldStatusScanner scanner = new WorldStatusScanner( () -> List.of( "a/uno" ),
				repo -> new HostLock.Status( true, false, true, false, "Vikkavv", Instant.now(), "sha",
						HostLock.HostDetails.empty(), List.of() ),
				null );

		scanner.tick();

		WorldStatusScanner.WorldStatus status = scanner.statusOf( "a/uno" ).orElseThrow();
		// Un lease caducado es un host muerto: la tarjeta debe decir libre
		assertTrue( !status.hosted() && status.stale() );
	}

	@Test
	void refreshNowForcesAFullRescan()
	{
		AtomicInteger reads = new AtomicInteger();
		WorldStatusScanner scanner = new WorldStatusScanner( () -> List.of( "a/uno" ), repo ->
		{
			reads.incrementAndGet();
			return free();
		}, null );

		scanner.tick();
		scanner.tick();
		assertEquals( 1, reads.get() );

		scanner.refreshNow();
		scanner.tick();
		assertEquals( 2, reads.get() );
	}

	@Test
	void aFailingReaderNeverKillsTheScanner()
	{
		AtomicInteger calls = new AtomicInteger();
		WorldStatusScanner scanner = new WorldStatusScanner( () -> List.of( "a/uno" ), repo ->
		{
			calls.incrementAndGet();
			throw new IllegalStateException( "red caida" );
		}, null );

		scanner.tick();
		scanner.tick();

		// El fallo no deja foto, asi que cada tick reintenta y ninguno propaga
		assertEquals( 2, calls.get() );
		assertTrue( scanner.snapshot().isEmpty() );
	}

	/** El 30-dic-2026 a las 8:24 se cayo la red: el mundo de otro salia «Libre» y sonaba «ha quedado libre». */
	@Test
	void anUnansweredQuestionIsNotAFreeWorld()
	{
		HostLock.Status hosted = new HostLock.Status( true, false, false, true, "Vikkavv", java.time.Instant.now(), "sha",
				HostLock.HostDetails.empty(), List.of() );
		HostLock.Status unknown = new HostLock.Status( false, false, false, false, null, null, null,
				HostLock.HostDetails.empty(), List.of(), false );
		java.util.concurrent.atomic.AtomicReference<HostLock.Status> current = new java.util.concurrent.atomic.AtomicReference<>( hosted );
		List<WorldStatusScanner.Transition> transitions = new ArrayList<>();
		WorldStatusScanner scanner = new WorldStatusScanner( () -> List.of( "a/uno" ), repo -> current.get(), null );
		scanner.setTransitionListener( transitions::add );
		scanner.tick();

		current.set( unknown );
		scanner.ageStatusForTests( "a/uno", 120 );
		scanner.tick();
		WorldStatusScanner.WorldStatus seen = scanner.statusOf( "a/uno" ).orElseThrow();
		assertTrue( !seen.known() && seen.hosted() && "Vikkavv".equals( seen.hostNickname() ) );
		assertTrue( transitions.isEmpty() );

		current.set( free() );
		scanner.ageStatusForTests( "a/uno", 120 );
		scanner.tick();
		assertTrue( scanner.statusOf( "a/uno" ).orElseThrow().known() );
		assertEquals( 1, transitions.size() );
	}

	@Test
	void firesTransitionsOnlyOnRealChanges()
	{
		java.util.concurrent.atomic.AtomicReference<HostLock.Status> current = new java.util.concurrent.atomic.AtomicReference<>(
				free() );
		List<WorldStatusScanner.Transition> transitions = new ArrayList<>();
		WorldStatusScanner scanner = new WorldStatusScanner( () -> List.of( "DCV05/farmland_mc" ),
				repo -> current.get(), null );
		scanner.setTransitionListener( transitions::add );

		// Primer avistamiento: nunca es transicion (evita rafagas al arrancar)
		scanner.tick();
		assertTrue( transitions.isEmpty() );

		// Refresco sin cambio real: silencio
		scanner.ageStatusForTests( "DCV05/farmland_mc", 120 );
		scanner.tick();
		assertTrue( transitions.isEmpty() );

		// Libre -> hosteado
		current.set( hostedBy( "Vikkavv" ) );
		scanner.ageStatusForTests( "DCV05/farmland_mc", 120 );
		scanner.tick();
		assertEquals( 1, transitions.size() );
		assertTrue( !transitions.get( 0 ).previous().hosted() && transitions.get( 0 ).current().hosted() );

		// Cambio de manos
		current.set( hostedBy( "OtherPeer" ) );
		scanner.ageStatusForTests( "DCV05/farmland_mc", 120 );
		scanner.tick();
		assertEquals( 2, transitions.size() );
		assertEquals( "OtherPeer", transitions.get( 1 ).current().hostNickname() );

		// Hosteado -> libre
		current.set( free() );
		scanner.ageStatusForTests( "DCV05/farmland_mc", 120 );
		scanner.tick();
		assertEquals( 3, transitions.size() );
	}

	@Test
	void announcesOnlyNewWantsToPlayAndNeverOnTheFirstSighting()
	{
		List<String> delivered = new ArrayList<>();
		List<HostLock.WantToPlay> wants = new ArrayList<>();
		HostLock.WantToPlay guest = new HostLock.WantToPlay( "guest", Instant.parse( "2026-09-11T00:00:00Z" ) );
		wants.add( guest );
		WorldStatusScanner scanner = new WorldStatusScanner( () -> List.of( "a/uno" ), repo -> free( List.copyOf( wants ) ), null );
		scanner.setWantToPlayListener( ( repo, want ) -> delivered.add( repo + ":" + want.nick() ) );

		// Primer avistamiento: lo que ya estaba no se anuncia (evita rafagas al arrancar)
		scanner.tick();
		assertTrue( delivered.isEmpty() );

		// Mismo estado en el siguiente refresco: nada nuevo
		scanner.ageStatusForTests( "a/uno", 120 );
		scanner.tick();
		assertTrue( delivered.isEmpty() );

		// Entra alguien nuevo: solo ese se anuncia
		wants.add( new HostLock.WantToPlay( "otro", Instant.parse( "2026-09-11T00:05:00Z" ) ) );
		scanner.ageStatusForTests( "a/uno", 120 );
		scanner.tick();
		assertEquals( List.of( "a/uno:otro" ), delivered );
	}
}
