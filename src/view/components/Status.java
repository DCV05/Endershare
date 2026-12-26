package view.components;

import view.dashboard.DashboardTheme;

import javax.swing.Icon;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Component;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Arc2D;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Path2D;

/**
 * Los estados de Innotraz. El color nunca va solo: cada uno tiene su figura, y
 * la palabra la pone quien lo pinta. Dibujados, porque «◐» no esta en todas las
 * letras de Windows.
 */
public enum Status
{
	OK( DashboardTheme.OK ), WARN( DashboardTheme.WARN ), BAD( DashboardTheme.STOP ), NONE( DashboardTheme.TEXT_MUTED ),
	BUSY( DashboardTheme.ACCENT );

	private static final int SIZE = 9;

	private final Color color;

	Status( Color color )
	{
		this.color = color;
	}

	public Color color()
	{
		return color;
	}

	public Icon icon()
	{
		Status status = this;
		return new Icon()
		{
			@Override
			public void paintIcon( Component component, Graphics graphics, int x, int y )
			{
				Graphics2D canvas = (Graphics2D) graphics.create();
				canvas.setRenderingHint( RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON );
				canvas.setRenderingHint( RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE );
				canvas.translate( x, y );
				canvas.setColor( color );
				canvas.setStroke( new BasicStroke( 1.4f ) );
				status.draw( canvas );
				canvas.dispose();
			}

			@Override
			public int getIconWidth()
			{
				return SIZE;
			}

			@Override
			public int getIconHeight()
			{
				return SIZE;
			}
		};
	}

	private void draw( Graphics2D canvas )
	{
		Ellipse2D ring = new Ellipse2D.Double( 0.7, 0.7, SIZE - 1.4, SIZE - 1.4 );
		switch( this )
		{
			case OK -> canvas.fill( new Ellipse2D.Double( 0, 0, SIZE, SIZE ) );
			case NONE -> canvas.draw( ring );
			case BUSY ->
			{
				canvas.draw( ring );
				canvas.fill( new Arc2D.Double( 0, 0, SIZE, SIZE, 90, 180, Arc2D.PIE ) );
			}
			case WARN ->
			{
				Path2D triangle = new Path2D.Double();
				triangle.moveTo( SIZE / 2.0, 0 );
				triangle.lineTo( SIZE, SIZE );
				triangle.lineTo( 0, SIZE );
				triangle.closePath();
				canvas.fill( triangle );
			}
			case BAD ->
			{
				canvas.setStroke( new BasicStroke( 2f ) );
				canvas.drawLine( 1, 1, SIZE - 1, SIZE - 1 );
				canvas.drawLine( SIZE - 1, 1, 1, SIZE - 1 );
			}
		}
	}
}
