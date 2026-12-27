package view.components;

import view.dashboard.DashboardTheme;

import javax.swing.JButton;
import javax.swing.plaf.basic.BasicButtonUI;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;

/** Una entrada del menu: icono, nombre y, en la activa, fondo y una raya de 2 a la izquierda. */
public final class NavItem extends JButton
{
	private final Icons icon;
	private boolean active;

	public NavItem( Icons icon, String text )
	{
		super( text );
		this.icon = icon;
		setFont( DashboardTheme.font( Font.PLAIN, DashboardTheme.BODY ) );
		setBorder( null );
		setOpaque( false );
		setContentAreaFilled( false );
		setRolloverEnabled( true );
		setCursor( Cursor.getPredefinedCursor( Cursor.HAND_CURSOR ) );
	}

	public void setActive( boolean active )
	{
		this.active = active;
		repaint();
	}

	@Override
	public void updateUI()
	{
		setUI( new BasicButtonUI() );
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension( 200, 32 );
	}

	@Override
	protected void paintComponent( Graphics graphics )
	{
		Graphics2D canvas = (Graphics2D) graphics.create();
		UiButton.applyTextHints( canvas );
		boolean hovered = getModel().isRollover();
		if( active || hovered )
		{
			canvas.setColor( active ? DashboardTheme.ACTIVE_BACKGROUND : DashboardTheme.HOVER_BACKGROUND );
			canvas.fillRect( 0, 0, getWidth(), getHeight() );
		}
		if( active )
		{
			canvas.setColor( DashboardTheme.ACCENT );
			canvas.fillRect( 0, 0, 2, getHeight() );
		}
		if( isFocusOwner() )
		{
			canvas.setColor( DashboardTheme.ACCENT );
			canvas.drawRect( 1, 1, getWidth() - 3, getHeight() - 3 );
		}
		icon.at( 15, active ? DashboardTheme.TEXT : DashboardTheme.TEXT_MUTED ).paintIcon( this, canvas, 16, (getHeight() - 15) / 2 );
		FontMetrics metrics = canvas.getFontMetrics( getFont() );
		canvas.setFont( getFont() );
		canvas.setColor( active || hovered ? DashboardTheme.TEXT : DashboardTheme.TEXT_MUTED );
		canvas.drawString( getText(), 42, (getHeight() - metrics.getHeight()) / 2 + metrics.getAscent() );
		canvas.dispose();
	}
}
