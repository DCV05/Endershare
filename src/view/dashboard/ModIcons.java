package view.dashboard;

import java.awt.Color;
import java.awt.Component;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.imageio.ImageIO;
import javax.swing.Icon;
import javax.swing.JLabel;
import javax.swing.SwingUtilities;

/**
 * Las imagenes de los mods. Se leen aparte y se guardan mientras la ventana siga
 * abierta; hasta que llegan, o si no hay, se ve un cuadro con su inicial.
 */
final class ModIcons
{
	interface Source
	{
		byte[] read() throws IOException;
	}

	private static final Map<String, Optional<BufferedImage>> KNOWN = new ConcurrentHashMap<>();
	private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout( Duration.ofSeconds( 10 ) ).build();
	private static final ExecutorService READERS = Executors.newFixedThreadPool( 3, task ->
	{
		Thread thread = new Thread( task, "endershare-mod-icons" );
		thread.setDaemon( true );
		return thread;
	} );

	private ModIcons()
	{
	}

	/** @param key lo que distingue esta imagen de las demas: su fichero o su direccion */
	static JLabel label( String name, int size, String key, Source source )
	{
		JLabel label                  = new JLabel();
		Optional<BufferedImage> known = KNOWN.get( key + size );
		label.setIcon( icon( name, size, known == null ? null : known.orElse( null ) ) );
		if( known == null && !key.isBlank() )
			READERS.execute( () ->
			{
				Optional<BufferedImage> read = read( size, source );
				KNOWN.put( key + size, read );
				read.ifPresent( image -> SwingUtilities.invokeLater( () -> label.setIcon( icon( name, size, image ) ) ) );
			} );
		return label;
	}

	static byte[] download( String address ) throws IOException
	{
		try
		{
			HttpRequest request = HttpRequest.newBuilder( URI.create( address ) ).timeout( Duration.ofSeconds( 20 ) ).build();
			HttpResponse<byte[]> response = HTTP.send( request, HttpResponse.BodyHandlers.ofByteArray() );
			return response.statusCode() == 200 ? response.body() : null;
		}
		catch( InterruptedException interrupted )
		{
			Thread.currentThread().interrupt();
			return null;
		}
	}

	/** Se guarda ya al tamaño de una pantalla retina: algunas vienen de 1.000 puntos. */
	private static Optional<BufferedImage> read( int size, Source source )
	{
		try
		{
			byte[] content         = source.read();
			BufferedImage original = content == null ? null : ImageIO.read( new ByteArrayInputStream( content ) );
			if( original == null )
				return Optional.empty();
			int side             = size * 2;
			BufferedImage result = new BufferedImage( side, side, BufferedImage.TYPE_INT_ARGB );
			Graphics2D canvas    = result.createGraphics();
			// Las pequeñas son dibujos de pixeles: suavizarlas las emborrona
			boolean pixels = original.getWidth() <= side;
			if( pixels )
				canvas.setRenderingHint( RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR );
			canvas.drawImage( pixels ? original : original.getScaledInstance( side, side, java.awt.Image.SCALE_AREA_AVERAGING ), 0, 0, side, side, null );
			canvas.dispose();
			return Optional.of( result );
		}
		catch( IOException | RuntimeException unreadable )
		{
			return Optional.empty();
		}
	}

	private static Icon icon( String name, int size, BufferedImage image )
	{
		return new Icon()
		{
			@Override
			public void paintIcon( Component component, Graphics graphics, int x, int y )
			{
				Graphics2D canvas = (Graphics2D) graphics.create();
				if( image != null )
				{
					canvas.setRenderingHint( RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR );
					canvas.drawImage( image, x, y, size, size, null );
				}
				else
				{
					Color muted = DashboardTheme.TEXT_MUTED;
					canvas.setRenderingHint( RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON );
					canvas.setColor( DashboardTheme.HAIRLINE );
					canvas.fillRect( x, y, size, size );
					canvas.setColor( muted );
					canvas.setFont( DashboardTheme.font( Font.BOLD, DashboardTheme.BODY ) );
					String initial      = name.isBlank() ? "?" : name.substring( 0, 1 ).toUpperCase();
					FontMetrics metrics = canvas.getFontMetrics();
					canvas.drawString( initial, x + (size - metrics.stringWidth( initial )) / 2, y + (size - metrics.getHeight()) / 2 + metrics.getAscent() );
				}
				canvas.dispose();
			}

			@Override
			public int getIconWidth()
			{
				return size;
			}

			@Override
			public int getIconHeight()
			{
				return size;
			}
		};
	}
}
