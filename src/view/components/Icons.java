package view.components;

import javax.swing.Icon;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Component;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Line2D;
import java.awt.geom.Path2D;
import java.awt.geom.Rectangle2D;

/**
 * Iconos de linea dibujados con Java2D sobre una rejilla de 24, como los de
 * Innotraz. Dibujados y no en imagen: toman el color del componente y se ven
 * nitidos en cualquier pantalla y tema.
 */
public enum Icons
{
	WORLDS
	{
		@Override
		void draw( Graphics2D canvas )
		{
			lines( canvas, true, 12, 3, 20, 7.5, 20, 16.5, 12, 21, 4, 16.5, 4, 7.5 );
			lines( canvas, false, 4, 7.5, 12, 12, 20, 7.5 );
			lines( canvas, false, 12, 12, 12, 21 );
		}
	},
	OVERVIEW
	{
		@Override
		void draw( Graphics2D canvas )
		{
			canvas.draw( new Rectangle2D.Double( 3.5, 3.5, 7, 9 ) );
			canvas.draw( new Rectangle2D.Double( 13.5, 3.5, 7, 5 ) );
			canvas.draw( new Rectangle2D.Double( 13.5, 11.5, 7, 9 ) );
			canvas.draw( new Rectangle2D.Double( 3.5, 15.5, 7, 5 ) );
		}
	},
	BACKUPS
	{
		@Override
		void draw( Graphics2D canvas )
		{
			canvas.draw( new Rectangle2D.Double( 3, 4, 18, 5 ) );
			lines( canvas, false, 5, 9, 5, 20, 19, 20, 19, 9 );
			lines( canvas, false, 10, 13, 14, 13 );
		}
	},
	CONNECTION
	{
		@Override
		void draw( Graphics2D canvas )
		{
			canvas.draw( new Ellipse2D.Double( 9, 3, 6, 6 ) );
			canvas.draw( new Ellipse2D.Double( 3, 15, 6, 6 ) );
			canvas.draw( new Ellipse2D.Double( 15, 15, 6, 6 ) );
			lines( canvas, false, 10.5, 8.7, 7.5, 15.3 );
			lines( canvas, false, 13.5, 8.7, 16.5, 15.3 );
		}
	},
	CONSOLE
	{
		@Override
		void draw( Graphics2D canvas )
		{
			lines( canvas, false, 4, 6, 10, 12, 4, 18 );
			lines( canvas, false, 12, 19, 20, 19 );
		}
	},
	SETTINGS
	{
		@Override
		void draw( Graphics2D canvas )
		{
			lines( canvas, false, 3, 7, 12, 7 );
			lines( canvas, false, 18, 7, 21, 7 );
			canvas.draw( new Ellipse2D.Double( 12, 4, 6, 6 ) );
			lines( canvas, false, 3, 17, 6, 17 );
			lines( canvas, false, 12, 17, 21, 17 );
			canvas.draw( new Ellipse2D.Double( 6, 14, 6, 6 ) );
		}
	},
	PREFERENCES
	{
		@Override
		void draw( Graphics2D canvas )
		{
			canvas.draw( new Ellipse2D.Double( 6, 6, 12, 12 ) );
			canvas.draw( new Ellipse2D.Double( 10, 10, 4, 4 ) );
			for( int tooth = 0; tooth < 8; tooth++ )
			{
				double angle = Math.PI * tooth / 4;
				canvas.draw( new Line2D.Double( 12 + 6 * Math.cos( angle ), 12 + 6 * Math.sin( angle ),
						12 + 9 * Math.cos( angle ), 12 + 9 * Math.sin( angle ) ) );
			}
		}
	},
	MODS
	{
		@Override
		void draw( Graphics2D canvas )
		{
			// Una pieza de rompecabezas: cuadro con un saliente arriba y otro a la derecha
			canvas.draw( new Rectangle2D.Double( 4, 9, 11, 11 ) );
			lines( canvas, false, 7.5, 9, 7.5, 5, 11.5, 5, 11.5, 9 );
			lines( canvas, false, 15, 12.5, 19, 12.5, 19, 16.5, 15, 16.5 );
		}
	},
	MORE
	{
		@Override
		void draw( Graphics2D canvas )
		{
			for( double center : new double[]{ 5, 12, 19 } )
				canvas.fill( new Ellipse2D.Double( center - 1.6, 10.4, 3.2, 3.2 ) );
		}
	};

	abstract void draw( Graphics2D canvas );

	/** El icono a un tamaño; con {@code color} null toma el del texto de su componente. */
	public Icon at( int size, Color color )
	{
		Icons shape = this;
		return new Icon()
		{
			@Override
			public void paintIcon( Component component, Graphics graphics, int x, int y )
			{
				Graphics2D canvas = (Graphics2D) graphics.create();
				canvas.setRenderingHint( RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON );
				canvas.setRenderingHint( RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE );
				canvas.translate( x, y );
				canvas.scale( size / 24.0, size / 24.0 );
				canvas.setColor( color == null ? component.getForeground() : color );
				canvas.setStroke( new BasicStroke( 2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND ) );
				shape.draw( canvas );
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

	private static void lines( Graphics2D canvas, boolean closed, double... points )
	{
		Path2D path = new Path2D.Double();
		path.moveTo( points[0], points[1] );
		for( int index = 2; index < points.length; index += 2 )
			path.lineTo( points[index], points[index + 1] );
		if( closed )
			path.closePath();
		canvas.draw( path );
	}
}
