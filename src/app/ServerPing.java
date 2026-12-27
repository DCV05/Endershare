package app;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Ping de lista de servidores de Minecraft (el mismo que hace el cliente al
 * abrir la pantalla de multijugador). Sirve para saber si un host esta VIVO de
 * verdad: contesta cualquier server Java (vanilla, Forge, Fabric, NeoForge) sin
 * mods ni configuracion, y de paso dice cuanta gente hay y que version corre.
 *
 * <p>Es la unica prueba de vida del candado de hosting: sin latidos ni relojes,
 * un host esta vivo si su server responde en la direccion que publico.</p>
 */
public final class ServerPing
{

	// ---- FASE 1 — Contrato ---------------------------------------------------

	public static final int DEFAULT_PORT = 25565;
	static final int TIMEOUT_MILLIS = 3000;
	/** Version de protocolo del handshake; para un status vale cualquiera. */
	private static final int PROTOCOL_VERSION = 47;
	private static final ObjectMapper JSON = new ObjectMapper();

	/** Resultado del ping; con {@code reachable=false} el resto de campos no significan nada. */
	public record Result( boolean reachable, int onlinePlayers, int maxPlayers, String version )
	{
		public static Result unreachable()
		{
			return new Result( false, -1, -1, null );
		}
	}

	private ServerPing()
	{
	}

	// ---- FASE 2 — Ping -------------------------------------------------------

	/**
	 * Pregunta a {@code host:puerto} (puerto 25565 si no se indica). Nunca lanza:
	 * cualquier fallo de red o de protocolo es "no contesta".
	 */
	public static Result ping( String address )
	{
		Result result = Result.unreachable();
		do
		{
			if( address == null || address.isBlank() )
				break;
			String host = address.trim();
			int port = DEFAULT_PORT;
			int colon = host.lastIndexOf( ':' );
			if( colon > 0 && host.indexOf( ':' ) == colon )
			{
				try
				{
					port = Integer.parseInt( host.substring( colon + 1 ) );
					host = host.substring( 0, colon );
				}
				catch( NumberFormatException notAPort )
				{
					break;
				}
			}
			try (Socket socket = new Socket())
			{
				socket.connect( new InetSocketAddress( host, port ), TIMEOUT_MILLIS );
				socket.setSoTimeout( TIMEOUT_MILLIS );
				OutputStream out = socket.getOutputStream();
				out.write( handshake( host, port ) );
				out.write( new byte[]{ 1, 0 } );
				out.flush();
				result = parseStatus( socket.getInputStream() );
			}
			catch( IOException | RuntimeException noAnswer )
			{
				// Silencio a proposito: el escaner pregunta cada minuto y un host apagado
				// es lo normal, no un error que loguear
			}
		} while( false );
		return result;
	}

	// ---- FASE 3 — Protocolo --------------------------------------------------

	private static byte[] handshake( String host, int port ) throws IOException
	{
		ByteArrayOutputStream packet = new ByteArrayOutputStream();
		packet.write( 0 );
		writeVarInt( packet, PROTOCOL_VERSION );
		byte[] hostBytes = host.getBytes( StandardCharsets.UTF_8 );
		writeVarInt( packet, hostBytes.length );
		packet.write( hostBytes );
		packet.write( (port >> 8) & 0xFF );
		packet.write( port & 0xFF );
		writeVarInt( packet, 1 );

		ByteArrayOutputStream framed = new ByteArrayOutputStream();
		writeVarInt( framed, packet.size() );
		framed.write( packet.toByteArray() );
		return framed.toByteArray();
	}

	/** Visible para tests: parsea la respuesta de status ya framed. */
	static Result parseStatus( InputStream raw ) throws IOException
	{
		DataInputStream in = new DataInputStream( raw );
		int packetLength = readVarInt( in );
		if( packetLength <= 0 )
			throw new IOException( "Empty status packet" );
		int packetId = readVarInt( in );
		if( packetId != 0 )
			throw new IOException( "Unexpected packet id " + packetId );
		int jsonLength = readVarInt( in );
		if( jsonLength <= 0 || jsonLength > 1_000_000 )
			throw new IOException( "Bad status length " + jsonLength );
		byte[] jsonBytes = new byte[jsonLength];
		in.readFully( jsonBytes );
		JsonNode status = JSON.readTree( new String( jsonBytes, StandardCharsets.UTF_8 ) );
		return new Result( true,
				status.path( "players" ).path( "online" ).asInt( -1 ),
				status.path( "players" ).path( "max" ).asInt( -1 ),
				status.path( "version" ).path( "name" ).asText( null ) );
	}

	static void writeVarInt( OutputStream out, int value ) throws IOException
	{
		int remaining = value;
		while( (remaining & ~0x7F) != 0 )
		{
			out.write( (remaining & 0x7F) | 0x80 );
			remaining >>>= 7;
		}
		out.write( remaining );
	}

	static int readVarInt( DataInputStream in ) throws IOException
	{
		int value = 0;
		int position = 0;
		while( true )
		{
			int current = in.readByte();
			value |= (current & 0x7F) << position;
			if( (current & 0x80) == 0 )
				break;
			position += 7;
			if( position >= 32 )
				throw new IOException( "VarInt too big" );
		}
		return value;
	}
}
