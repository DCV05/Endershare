package view.components;

import view.dashboard.DashboardTheme;
import view.dashboard.DashboardTheme.ButtonKind;

import javax.swing.BorderFactory;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JMenuItem;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.border.AbstractBorder;
import javax.swing.border.Border;
import java.awt.Color;
import java.awt.Component;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Insets;

/**
 * Piezas de Innotraz en Swing: bloque con titulo y un boton, fila de dato, texto
 * que parte lineas y menu «…». Las pantallas y las ventanas se montan con estas
 * y no dibujan las suyas.
 */
public final class Ui
{
	/** Alto de fila, margen de pagina y hueco entre bloques, los de Innotraz. */
	public static final int ROW      = 48;
	public static final int PAGE_PAD = 32;
	public static final int GAP      = 24;

	private Ui()
	{
	}

	// ---- FASE 1 — Texto -----------------------------------------------------

	public static JLabel text( String value )
	{
		return DashboardTheme.label( value, DashboardTheme.TEXT, DashboardTheme.BODY, Font.PLAIN );
	}

	public static JLabel dim( String value )
	{
		return DashboardTheme.label( value, DashboardTheme.TEXT_MUTED, DashboardTheme.BODY, Font.PLAIN );
	}

	public static JLabel caption( String value )
	{
		return DashboardTheme.label( value, DashboardTheme.TEXT_MUTED, DashboardTheme.LABEL, Font.PLAIN );
	}

	public static JLabel title( String value )
	{
		return DashboardTheme.label( value, DashboardTheme.TEXT, DashboardTheme.TITLE, Font.BOLD );
	}

	/** Parrafo que ocupa las lineas que necesite; se puede seleccionar para copiar un error. */
	public static JTextArea paragraph( String value, Color color )
	{
		JTextArea area = new JTextArea( value );
		area.setEditable( false );
		area.setFocusable( false );
		area.setLineWrap( true );
		area.setWrapStyleWord( true );
		area.setOpaque( false );
		area.setBorder( null );
		area.setForeground( color );
		area.setFont( DashboardTheme.font( Font.PLAIN, DashboardTheme.BODY ) );
		return area;
	}

	/** Estado: figura y palabra. «Bien» no lleva color en la palabra; destaca lo que no va bien. */
	public static void mark( JLabel label, Status status, String word )
	{
		label.setIcon( status.icon() );
		label.setIconTextGap( 7 );
		label.setText( word );
		label.setForeground( status == Status.WARN || status == Status.BAD ? status.color() : DashboardTheme.TEXT );
	}

	// ---- FASE 2 — Cajas -----------------------------------------------------

	public static JPanel stack( int gap, Component... children )
	{
		return fill( new JPanel( new Layouts.Stack( gap ) ), children );
	}

	/** Columnas; el significado de {@code spec} esta en {@link Layouts.Columns}. */
	public static JPanel columns( int gap, double[] spec, Component... children )
	{
		return fill( new JPanel( new Layouts.Columns( gap, false, spec ) ), children );
	}

	private static JPanel fill( JPanel panel, Component... children )
	{
		panel.setOpaque( false );
		for( Component child : children )
			panel.add( child );
		return panel;
	}

	/** Bloque: borde fino, titulo a la izquierda y, si lo hay, UN boton a la derecha. */
	public static JPanel block( JLabel title, Component action, Component... body )
	{
		JPanel block = new JPanel( new Layouts.Stack( 0 ) );
		block.setBackground( DashboardTheme.PANEL_BACKGROUND );
		block.setBorder( DashboardTheme.sectionBorder() );
		if( title != null )
		{
			title.setFont( DashboardTheme.font( Font.BOLD, DashboardTheme.BODY ) );
			title.setForeground( DashboardTheme.TEXT );
			double[] spec = action == null ? new double[]{ -1 } : new double[]{ -1, 0 };
			JPanel heading = new JPanel( new Layouts.Columns( 12, false, spec ).keeping( UiButton.HEIGHT ) );
			heading.setOpaque( false );
			heading.add( title );
			if( action != null )
				heading.add( action );
			heading.setBorder( BorderFactory.createCompoundBorder( bottomLine(), BorderFactory.createEmptyBorder( 7, 16, 7, 8 ) ) );
			block.add( heading );
		}
		for( Component child : body )
			block.add( child );
		return block;
	}

	/** Fila «rotulo / dato» de un bloque. */
	public static JPanel row( JLabel label, JComponent value )
	{
		label.setForeground( DashboardTheme.TEXT_MUTED );
		JPanel row = columns( 16, new double[]{ 190, -1 }, label, value );
		row.setBorder( BorderFactory.createCompoundBorder( bottomLine(), BorderFactory.createEmptyBorder( 11, 16, 11, 16 ) ) );
		return row;
	}

	public static JPanel padded( Component child )
	{
		JPanel panel = stack( 0, child );
		panel.setBorder( BorderFactory.createEmptyBorder( 14, 16, 14, 16 ) );
		return panel;
	}

	/** Botones a la derecha del todo. */
	public static JPanel trailing( Component... buttons )
	{
		return fill( new JPanel( new Layouts.Trailing( 8 ) ), buttons );
	}

	/** Linea fina entre filas. La ultima no la lleva: ya cierra el borde del bloque. */
	public static Border bottomLine()
	{
		return new AbstractBorder()
		{
			@Override
			public void paintBorder( Component component, Graphics graphics, int x, int y, int width, int height )
			{
				java.awt.Container parent = component.getParent();
				boolean last = parent != null && parent.getComponent( parent.getComponentCount() - 1 ) == component;
				if( last )
					return;
				graphics.setColor( DashboardTheme.HAIRLINE );
				graphics.fillRect( x, y + height - 1, width, 1 );
			}

			@Override
			public Insets getBorderInsets( Component component, Insets insets )
			{
				insets.set( 0, 0, 1, 0 );
				return insets;
			}
		};
	}

	public static JScrollPane scroll( Component content, Color background )
	{
		JScrollPane scroll = new JScrollPane( content );
		scroll.setBorder( BorderFactory.createEmptyBorder() );
		scroll.setBackground( background );
		scroll.getViewport().setBackground( background );
		scroll.getVerticalScrollBar().setUnitIncrement( 16 );
		return scroll;
	}

	// ---- FASE 3 — Acciones --------------------------------------------------

	public static UiButton button( String text, ButtonKind kind, Runnable action )
	{
		UiButton button = new UiButton( text, kind );
		button.addActionListener( event -> action.run() );
		return button;
	}

	public static JMenuItem item( String text, Runnable action )
	{
		JMenuItem item = new JMenuItem( text );
		item.setFont( DashboardTheme.font( Font.PLAIN, DashboardTheme.BODY ) );
		item.addActionListener( event -> action.run() );
		return item;
	}

	/** Boton «…»: el menu se monta al abrirlo, asi que siempre sale con lo que se puede hacer ahora. */
	public static UiButton menu( String name, java.util.function.Consumer<JPopupMenu> fill )
	{
		UiButton button = UiButton.icon( Icons.MORE, name );
		button.addActionListener( event ->
		{
			JPopupMenu menu = new JPopupMenu();
			fill.accept( menu );
			menu.show( button, button.getWidth() - menu.getPreferredSize().width, button.getHeight() + 2 );
		} );
		return button;
	}
}
