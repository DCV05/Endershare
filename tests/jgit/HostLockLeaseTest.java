package jgit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;

import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Contrato del fichero {@code endershare.json}: lo que escribe un host es lo que leen los demas. */
class HostLockLeaseTest
{

	@AfterEach
	void clearPublishedDetails()
	{
		HostLock.clearPublishedDetails();
	}

	@Test
	void theFileCarriesHostAddressAndVersionAndReadsThemBack()
	{
		HostLock.HostDetails published = new HostLock.HostDetails( "farm.craft.ply.gg:12345", -1, -1, "1.19" );
		Instant since = Instant.parse( "2026-09-11T00:00:00Z" );

		ObjectNode file = HostLock.lockJson( "DCV05", since, published, List.of() );
		HostLock.HostDetails read = HostLock.detailsFrom( file );

		assertEquals( "DCV05", file.path( "host" ).asText() );
		assertEquals( since.toString(), file.path( "since" ).asText() );
		assertEquals( "farm.craft.ply.gg:12345", read.tunnelAddress() );
		assertEquals( "1.19", read.minecraftVersion() );
		// Los jugadores nunca viajan en el fichero: se ven en vivo con el ping
		assertFalse( file.has( "online_players" ) );
		assertFalse( file.has( "max_players" ) );
	}

	@Test
	void aFreeWorldHasNullHostAndNoDetails()
	{
		ObjectNode file = HostLock.lockJson( null, null, new HostLock.HostDetails( "x:1", -1, -1, "1.19" ), List.of() );

		assertTrue( file.has( "host" ) && file.path( "host" ).isNull() );
		assertFalse( file.has( "since" ) );
		assertFalse( file.has( "address" ) );
		assertFalse( file.has( "mc_version" ) );
		assertTrue( file.path( "wants_to_play" ).isArray() );
	}

	@Test
	void aFileWithoutOptionalFieldsStillReads()
	{
		// Un peer que solo escribio el host no rompe a los lectores
		ObjectNode minimal = GitUtils.JSON_MAPPER.createObjectNode().put( "host", "Vikkavv" );

		HostLock.HostDetails read = HostLock.detailsFrom( minimal );

		assertNull( read.tunnelAddress() );
		assertEquals( -1, read.onlinePlayers() );
		assertEquals( -1, read.maxPlayers() );
		assertNull( read.minecraftVersion() );
		assertTrue( HostLock.wantsFrom( minimal ).isEmpty() );
	}

	@Test
	void emptyDetailsWriteNoOptionalFields()
	{
		ObjectNode file = HostLock.lockJson( "DCV05", Instant.now(), HostLock.HostDetails.empty(), List.of() );

		assertFalse( file.has( "address" ) );
		assertFalse( file.has( "mc_version" ) );
		assertTrue( file.has( "host" ) && file.has( "since" ) );
	}

	@Test
	void wantsToPlayExpireOnTheWayInAndOut()
	{
		Instant fresh = Instant.now().minusSeconds( 60 );
		Instant old = Instant.now().minusSeconds( HostLock.WANT_TO_PLAY_MAX_AGE_SECONDS + 60 );
		ObjectNode file = HostLock.lockJson( null, null, HostLock.HostDetails.empty(),
				List.of( new HostLock.WantToPlay( "Vikkavv", fresh ), new HostLock.WantToPlay( "Olvidado", old ) ) );

		assertEquals( 1, file.path( "wants_to_play" ).size() );
		List<HostLock.WantToPlay> read = HostLock.wantsFrom( file );
		assertEquals( 1, read.size() );
		assertEquals( "Vikkavv", read.get( 0 ).nick() );
		assertEquals( fresh, read.get( 0 ).at() );
	}
}
