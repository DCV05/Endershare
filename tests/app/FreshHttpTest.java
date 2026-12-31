package app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

class FreshHttpTest
{
	/** La conexion guardada deja de llevar a ninguna parte, como al cambiar de wifi a cable. */
	@Test
	void afterADeadConnectionTheNextRequestOpensAnother() throws Exception
	{
		AtomicBoolean firstIsDead = new AtomicBoolean();
		try (ServerSocket server = new ServerSocket( 0, 5, InetAddress.getLoopbackAddress() ))
		{
			Thread accepts = new Thread( () ->
			{
				for( int number = 1;; number++ )
				{
					try
					{
						Socket connection = server.accept();
						boolean first     = number == 1;
						Thread answers    = new Thread( () -> answer( connection, () -> first && firstIsDead.get() ) );
						answers.setDaemon( true );
						answers.start();
					}
					catch( java.io.IOException closed )
					{
						return;
					}
				}
			} );
			accepts.setDaemon( true );
			accepts.start();

			FreshHttp http      = new FreshHttp( Duration.ofSeconds( 2 ) );
			HttpRequest request = HttpRequest.newBuilder( URI.create( "http://127.0.0.1:" + server.getLocalPort() + "/" ) ).timeout( Duration.ofMillis( 700 ) ).build();
			assertEquals( "hola", http.send( request, HttpResponse.BodyHandlers.ofString() ).body() );

			firstIsDead.set( true );
			assertThrows( HttpTimeoutException.class, () -> http.send( request, HttpResponse.BodyHandlers.ofString() ) );

			assertEquals( "hola", http.send( request, HttpResponse.BodyHandlers.ofString() ).body() );
		}
	}

	/** Una noche sin internet son miles de fallos: no pueden dejar un hilo cada uno. */
	@Test
	void manyFailuresDoNotPileUpThreads() throws Exception
	{
		int closedPort;
		try (ServerSocket taken = new ServerSocket( 0, 1, InetAddress.getLoopbackAddress() ))
		{
			closedPort = taken.getLocalPort();
		}
		FreshHttp http      = new FreshHttp( Duration.ofSeconds( 1 ) );
		HttpRequest request = HttpRequest.newBuilder( URI.create( "http://127.0.0.1:" + closedPort + "/" ) ).build();
		for( int failure = 0; failure < 300; failure++ )
			assertThrows( java.io.IOException.class, () -> http.send( request, HttpResponse.BodyHandlers.ofString() ) );
		Thread.sleep( 500 );
		long alive = Thread.getAllStackTraces().keySet().stream().filter( thread -> thread.getName().contains( "SelectorManager" ) ).count();
		org.junit.jupiter.api.Assertions.assertTrue( alive < 50, alive + " hilos" );
	}

	private static void answer( Socket connection, java.util.function.BooleanSupplier isDead )
	{
		try (connection)
		{
			InputStream in = connection.getInputStream();
			int blank      = 0;
			for( int read = in.read(); read >= 0; read = in.read() )
			{
				blank = read == '\n' || read == '\r' ? blank + 1 : 0;
				if( blank < 4 )
					continue;
				blank = 0;
				if( !isDead.getAsBoolean() )
					connection.getOutputStream().write( "HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\nhola".getBytes( StandardCharsets.UTF_8 ) );
			}
		}
		catch( java.io.IOException closed )
		{
			// El cliente se ha ido
		}
	}
}
