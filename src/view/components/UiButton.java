package view.components;

import view.dashboard.DashboardTheme;
import view.dashboard.DashboardTheme.ButtonKind;

import javax.swing.Icon;
import javax.swing.JButton;
import javax.swing.plaf.basic.BasicButtonUI;
import java.awt.AlphaComposite;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Toolkit;
import java.util.Map;

/**
 * El boton de Innotraz: 32 de alto, borde fino, esquinas rectas y frase normal.
 * Se pinta entero aqui en vez de con el tema de Swing para que los cuatro tipos
 * se vean igual en Mac y en Windows, tambien apagados y con el teclado encima.
 */
public class UiButton extends JButton
{
	static final int HEIGHT = 32;
	private static final int PADDING = 12;
	private static final int ICON_GAP = 8;

	private ButtonKind kind;

	public UiButton( String text, ButtonKind kind )
	{
		super( text );
		this.kind = kind;
		setFont( DashboardTheme.font( Font.PLAIN, DashboardTheme.BODY ) );
		setBorder( null );
		setOpaque( false );
		setContentAreaFilled( false );
		setRolloverEnabled( true );
		setCursor( Cursor.getPredefinedCursor( Cursor.HAND_CURSOR ) );
	}

	/** Boton cuadrado de solo icono; {@code name} es lo que lee el lector de pantalla. */
	public static UiButton icon( Icons icon, String name )
	{
		UiButton button = new UiButton( "", ButtonKind.QUIET );
		button.setIcon( icon.at( 16, null ) );
		button.setToolTipText( name );
		button.getAccessibleContext().setAccessibleName( name );
		return button;
	}

	public void setKind( ButtonKind kind )
	{
		this.kind = kind;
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
		String text = getText() == null ? "" : getText();
		int width = text.isEmpty() ? HEIGHT : getFontMetrics( getFont() ).stringWidth( text ) + 2 * PADDING;
		if( getIcon() != null && !text.isEmpty() )
			width += getIcon().getIconWidth() + ICON_GAP;
		return new Dimension( width, HEIGHT );
	}

	@Override
	public Dimension getMinimumSize()
	{
		return getPreferredSize();
	}

	@Override
	public Dimension getMaximumSize()
	{
		return getPreferredSize();
	}

	@Override
	protected void paintComponent( Graphics graphics )
	{
		Graphics2D canvas = (Graphics2D) graphics.create();
		applyTextHints( canvas );
		// La principal apagada va en gris: el azul aclarado se comia su propia letra
		ButtonKind kind = !isEnabled() && this.kind == ButtonKind.PRIMARY ? ButtonKind.SECONDARY : this.kind;
		if( !isEnabled() )
			canvas.setComposite( AlphaComposite.getInstance( AlphaComposite.SRC_OVER, 0.5f ) );
		boolean hovered = isEnabled() && getModel().isRollover();

		// Fondo y tinta de cada tipo; el rojo se rellena solo al ir a pulsarlo
		Color fill = switch( kind )
		{
			case PRIMARY -> DashboardTheme.ACCENT;
			case DANGER -> hovered ? DashboardTheme.STOP : null;
			case SECONDARY, QUIET, LINK -> hovered ? DashboardTheme.HOVER_BACKGROUND : null;
		};
		Color ink = switch( kind )
		{
			case PRIMARY -> DashboardTheme.ON_ACCENT;
			case DANGER -> hovered ? DashboardTheme.PANEL_BACKGROUND : DashboardTheme.STOP;
			case SECONDARY -> DashboardTheme.TEXT;
			case QUIET -> hovered ? DashboardTheme.TEXT : DashboardTheme.TEXT_MUTED;
			case LINK -> DashboardTheme.ACCENT;
		};
		Color edge = switch( kind )
		{
			case PRIMARY -> DashboardTheme.ACCENT;
			case DANGER -> DashboardTheme.STOP;
			case SECONDARY -> hovered ? DashboardTheme.TEXT_MUTED : DashboardTheme.BORDER;
			case QUIET, LINK -> null;
		};
		if( fill != null )
		{
			canvas.setColor( fill );
			canvas.fillRect( 0, 0, getWidth(), getHeight() );
			if( kind == ButtonKind.PRIMARY && hovered )
			{
				canvas.setColor( new Color( 255, 255, 255, 28 ) );
				canvas.fillRect( 0, 0, getWidth(), getHeight() );
			}
		}
		if( edge != null )
		{
			canvas.setColor( edge );
			canvas.drawRect( 0, 0, getWidth() - 1, getHeight() - 1 );
		}
		if( isFocusOwner() )
		{
			canvas.setColor( kind == ButtonKind.PRIMARY ? DashboardTheme.ON_ACCENT : DashboardTheme.ACCENT );
			canvas.drawRect( 2, 2, getWidth() - 5, getHeight() - 5 );
		}
		paintContent( canvas, ink );
		canvas.dispose();
	}

	private void paintContent( Graphics2D canvas, Color ink )
	{
		String text = getText() == null ? "" : getText();
		Icon icon = getIcon();
		FontMetrics metrics = canvas.getFontMetrics( getFont() );
		int content = metrics.stringWidth( text );
		if( icon != null )
			content += icon.getIconWidth() + (text.isEmpty() ? 0 : ICON_GAP);
		int left = (getWidth() - content) / 2;
		if( icon != null )
		{
			setForeground( ink );
			icon.paintIcon( this, canvas, left, (getHeight() - icon.getIconHeight()) / 2 );
			left += icon.getIconWidth() + ICON_GAP;
		}
		canvas.setFont( getFont() );
		canvas.setColor( ink );
		canvas.drawString( text, left, (getHeight() - metrics.getHeight()) / 2 + metrics.getAscent() );
	}

	/** El suavizado de letra del sistema: sin el, lo pintado a mano se ve mas basto que el resto. */
	static void applyTextHints( Graphics2D canvas )
	{
		Object hints = Toolkit.getDefaultToolkit().getDesktopProperty( "awt.font.desktophints" );
		if( hints instanceof Map<?, ?> desktopHints )
			canvas.addRenderingHints( desktopHints );
		else
			canvas.setRenderingHint( java.awt.RenderingHints.KEY_TEXT_ANTIALIASING, java.awt.RenderingHints.VALUE_TEXT_ANTIALIAS_ON );
	}
}
