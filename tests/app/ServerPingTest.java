package app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

class ServerPingTest
{

	@Test
	void varIntsRoundTrip() throws IOException
	{
		for( int value : new int[]{ 0, 1, 127, 128, 300, 25565, Integer.MAX_VALUE } )
		{
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			ServerPing.writeVarInt( out, value );
			assertEquals( value, ServerPing.readVarInt( new DataInputStream( new ByteArrayInputStream( out.toByteArray() ) ) ) );
		}
	}

	@Test
	void parsesAStatusResponseLikeAForgeServerSends() throws IOException
	{
		String json = "{\"version\":{\"name\":\"1.19\",\"protocol\":759},\"players\":{\"max\":4,\"online\":2,\"sample\":[]},"
				+ "\"description\":{\"text\":\"farmland\"},\"forgeData\":{\"mods\":[]}}";
		ServerPing.Result result = ServerPing.parseStatus( new ByteArrayInputStream( framedStatus( json ) ) );

		assertTrue( result.reachable() );
		assertEquals( 2, result.onlinePlayers() );
		assertEquals( 4, result.maxPlayers() );
		assertEquals( "1.19", result.version() );
	}

	@Test
	void aClosedPortIsUnreachableWithoutThrowing() throws IOException
	{
		int freePort;
		try (ServerSocket probe = new ServerSocket( 0 ))
		{
			freePort = probe.getLocalPort();
		}
		ServerPing.Result result = ServerPing.ping( "127.0.0.1:" + freePort );
		assertFalse( result.reachable() );
		assertFalse( ServerPing.ping( null ).reachable() );
		assertFalse( ServerPing.ping( "sin puerto valido:abc" ).reachable() );
	}

	@Test
	void talksTheHandshakeToAFakeServerAndReadsItsStatus() throws Exception
	{
		String json = "{\"version\":{\"name\":\"1.21.7\"},\"players\":{\"max\":20,\"online\":0}}";
		try (ServerSocket fake = new ServerSocket())
		{
			fake.bind( new InetSocketAddress( "127.0.0.1", 0 ) );
			Thread server = new Thread( () ->
			{
				try (Socket client = fake.accept())
				{
					DataInputStream in = new DataInputStream( client.getInputStream() );
					// Handshake: largo, id 0, protocolo, host, puerto, estado 1
					ServerPing.readVarInt( in );
					assertEquals( 0, ServerPing.readVarInt( in ) );
					ServerPing.readVarInt( in );
					byte[] host = new byte[ServerPing.readVarInt( in )];
					in.readFully( host );
					in.readUnsignedShort();
					assertEquals( 1, ServerPing.readVarInt( in ) );
					// Status request: largo 1, id 0
					assertEquals( 1, ServerPing.readVarInt( in ) );
					assertEquals( 0, ServerPing.readVarInt( in ) );
					client.getOutputStream().write( framedStatus( json ) );
					client.getOutputStream().flush();
				}
				catch( IOException failure )
				{
					throw new AssertionError( failure );
				}
			}, "fake-minecraft" );
			server.start();

			ServerPing.Result result = ServerPing.ping( "127.0.0.1:" + fake.getLocalPort() );
			server.join( 5000 );
			assertTrue( result.reachable() );
			assertEquals( 20, result.maxPlayers() );
			assertEquals( "1.21.7", result.version() );
		}
	}

	private static byte[] framedStatus( String json ) throws IOException
	{
		byte[] body = json.getBytes( StandardCharsets.UTF_8 );
		ByteArrayOutputStream packet = new ByteArrayOutputStream();
		packet.write( 0 );
		ServerPing.writeVarInt( packet, body.length );
		packet.write( body );
		ByteArrayOutputStream framed = new ByteArrayOutputStream();
		ServerPing.writeVarInt( framed, packet.size() );
		framed.write( packet.toByteArray() );
		return framed.toByteArray();
	}
}
