package gg.playit.control;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketException;
import java.nio.ByteBuffer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import gg.playit.messages.AgentSessionId;
import gg.playit.messages.ControlFeedReader;

/** Un playit de mentira que contesta a los pings, se calla o deja de reconocer la sesion. */
class PlayitControlChannelTest
{
	private enum Mood
	{
		FINE, SILENT, FORGOT_US, REFUSES
	}

	private volatile Mood mood = Mood.FINE;
	private DatagramSocket playit;
	private PlayitControlChannel channel;

	@BeforeEach
	void open() throws Exception
	{
		PlayitControlChannel.silenceNanos  = 2_000_000_000L;
		PlayitControlChannel.receiveMillis = 100;
		playit = new DatagramSocket( 0, InetAddress.getLoopbackAddress() );
		Thread server = new Thread( this::serve );
		server.setDaemon( true );
		server.start();

		channel = new PlayitControlChannel();
		channel.socket         = new DatagramSocket();
		channel.controlAddress = InetAddress.getLoopbackAddress();
		channel.controlPort    = playit.getLocalPort();
		channel.registered     = new ControlFeedReader.AgentRegistered();
		channel.registered.id  = new AgentSessionId();
		channel.registered.expiresAt = System.currentTimeMillis() + 600_000;
	}

	@AfterEach
	void close() throws Exception
	{
		PlayitControlChannel.silenceNanos  = 15_000_000_000L;
		PlayitControlChannel.receiveMillis = 3_000;
		channel.close();
		playit.close();
	}

	private void serve()
	{
		byte[] received = new byte[2048];
		try
		{
			while( true )
			{
				DatagramPacket ping = new DatagramPacket( received, received.length );
				playit.receive( ping );
				if( mood == Mood.SILENT )
					continue;
				ByteBuffer out = ByteBuffer.allocate( 200 );
				out.putInt( 1 ).putLong( 200 );
				if( mood == Mood.REFUSES )
					out.putInt( 3 );
				else
				{
					long now = System.currentTimeMillis();
					out.putInt( 1 ).putLong( now ).putLong( now ).putLong( 7 ).putInt( 1 );
					for( int address = 0; address < 2; address++ )
						out.put( (byte) 4 ).put( new byte[]{ 127, 0, 0, 1 } ).putShort( (short) 5525 );
					if( mood == Mood.FINE )
						out.put( (byte) 1 ).putLong( now + 600_000 );
					else
						out.put( (byte) 0 );
				}
				playit.send( new DatagramPacket( out.array(), out.position(), ping.getSocketAddress() ) );
			}
		}
		catch( SocketException closed )
		{
			// Fin de la prueba
		}
		catch( Exception unexpected )
		{
			throw new IllegalStateException( unexpected );
		}
	}

	private String lostAfter( long millis ) throws Exception
	{
		long end = System.currentTimeMillis() + millis;
		while( System.currentTimeMillis() < end && channel.whyLost() == null )
			channel.update();
		return channel.whyLost();
	}

	@Test
	void aChannelThatAnswersIsNotLost() throws Exception
	{
		assertNull( lostAfter( 3_500 ) );
	}

	/** El corte de red del 30-dic-2026: nadie contesta y nadie da error. */
	@Test
	void silenceIsNoticed() throws Exception
	{
		channel.update();
		mood = Mood.SILENT;
		String why = lostAfter( 8_000 );
		assertNotNull( why );
		assertTrue( why.contains( "no contesta" ), why );
	}

	/** Al cambiar de red, playit contesta a los pings pero ya no nos manda a nadie. */
	@Test
	void aForgottenSessionIsNoticedToo() throws Exception
	{
		channel.update();
		mood = Mood.FORGOT_US;
		String why = lostAfter( 8_000 );
		assertNotNull( why );
		assertTrue( why.contains( "sesion" ), why );
	}

	@Test
	void refusalsDoNotCountAsAnswers() throws Exception
	{
		channel.update();
		mood = Mood.REFUSES;
		assertNotNull( lostAfter( 8_000 ) );
	}
}
