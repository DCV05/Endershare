package view.components;

import static app.Texts.tr;

import view.dashboard.DashboardTheme;
import view.dashboard.DashboardTheme.ButtonKind;

import javax.swing.BorderFactory;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JPanel;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Frame;
import java.awt.GraphicsEnvironment;
import java.awt.KeyboardFocusManager;
import java.awt.Window;
import java.awt.event.KeyEvent;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Ventanas de aviso y de pregunta con la forma de Innotraz: 480 de ancho, un
 * titulo, una frase y la accion a la derecha.
 *
 * <p>Se pueden llamar desde cualquier hilo. Los avisos no esperan respuesta y
 * vuelven al momento: un hilo de trabajo parado en un aviso mientras la ventana
 * espera a ese hilo es un bloqueo sin salida. Las preguntas si esperan.</p>
 */
public final class Dialogs
{
	public static final int WIDTH = 480;

	private Dialogs()
	{
	}

	// ---- FASE 1 — Avisos y preguntas ----------------------------------------

	public static void info( String title, String message )
	{
		tell( title, message, null );
	}

	public static void error( String title, String message )
	{
		tell( title, message, Status.BAD );
	}

	/** El aviso corriente de los servicios: lo que ha fallado, bajo un titulo comun. */
	public static void error( String message )
	{
		error( tr( "Something went wrong" ), message );
	}

	private static void tell( String title, String message, Status status )
	{
		if( GraphicsEnvironment.isHeadless() )
		{
			app.Log.event( "UI", title + ": " + message );
			return;
		}
		Runnable show = () -> ask( title, message, status, ButtonKind.PRIMARY, tr( "Got it" ) );
		if( SwingUtilities.isEventDispatchThread() )
			show.run();
		else
			SwingUtilities.invokeLater( show );
	}

	/** Pregunta de si o no; cerrar la ventana es «no». */
	public static boolean confirm( String title, String message, String action )
	{
		return choose( title, message, null, ButtonKind.PRIMARY, action, tr( "Cancel" ) ) == 0;
	}

	/** Igual, para lo que puede hacer daño: boton rojo y el foco puesto en «Cancelar». */
	public static boolean confirmDanger( String title, String message, String action )
	{
		return choose( title, message, Status.WARN, ButtonKind.DANGER, action, tr( "Cancel" ) ) == 0;
	}

	/**
	 * Varias salidas con nombre propio.
	 *
	 * @param actions la primera es la principal y va a la derecha del todo
	 * @return la elegida, o -1 si se cierra la ventana sin elegir
	 */
	public static int choose( String title, String message, Status status, ButtonKind mainKind, String... actions )
	{
		if( GraphicsEnvironment.isHeadless() )
			return -1;
		if( SwingUtilities.isEventDispatchThread() )
			return ask( title, message, status, mainKind, actions );
		AtomicInteger answer = new AtomicInteger( -1 );
		waitOnEventThread( () -> answer.set( ask( title, message, status, mainKind, actions ) ) );
		return answer.get();
	}

	/** Elegir uno de una lista; null si se cancela. */
	public static String select( String title, String message, String action, List<String> options )
	{
		AtomicReference<String> answer = new AtomicReference<>();
		Runnable show = () ->
		{
			JComboBox<String> list = new JComboBox<>( options.toArray( String[]::new ) );
			FormWindow form = new FormWindow( title, message, action );
			form.field( tr( "Version" ), list, null );
			form.onAction( () -> null, () -> answer.set( (String) list.getSelectedItem() ) );
			form.open();
		};
		if( GraphicsEnvironment.isHeadless() )
			return null;
		if( SwingUtilities.isEventDispatchThread() )
			show.run();
		else
			waitOnEventThread( show );
		return answer.get();
	}

	private static void waitOnEventThread( Runnable work )
	{
		try
		{
			SwingUtilities.invokeAndWait( work );
		}
		catch( InterruptedException interrupted )
		{
			Thread.currentThread().interrupt();
		}
		catch( java.lang.reflect.InvocationTargetException windowFailure )
		{
			// Sin ventana se contesta «no», que es siempre el camino seguro
			app.Log.event( "UI", "Una ventana de pregunta no pudo mostrarse", windowFailure );
		}
	}

	private static int ask( String title, String message, Status status, ButtonKind mainKind, String... actions )
	{
		int[] answer = { -1 };
		JDialog window = window( title );
		JPanel buttons = buttonRow();
		UiButton main = null;
		UiButton safe = null;
		for( int index = actions.length - 1; index >= 0; index-- )
		{
			int chosen = index;
			UiButton button = Ui.button( actions[index], index == 0 ? mainKind : ButtonKind.SECONDARY, () ->
			{
				answer[0] = chosen;
				window.dispose();
			} );
			buttons.add( button );
			if( index == 0 )
				main = button;
			else
				safe = button;
		}
		javax.swing.JLabel heading = Ui.title( title );
		if( status != null )
		{
			heading.setIcon( status.icon() );
			heading.setIconTextGap( 10 );
		}
		JPanel content = Ui.stack( 12, heading, Ui.paragraph( message, DashboardTheme.TEXT_MUTED ) );
		UiButton initial = mainKind == ButtonKind.DANGER && safe != null ? safe : main;
		show( window, content, buttons, WIDTH, initial );
		return answer[0];
	}

	// ---- FASE 2 — El marco comun --------------------------------------------

	static JDialog window( String title )
	{
		JDialog window = new JDialog( owner(), title, java.awt.Dialog.ModalityType.APPLICATION_MODAL );
		window.setDefaultCloseOperation( JDialog.DISPOSE_ON_CLOSE );
		window.setResizable( false );
		DashboardTheme.matchTitleBar( window.getRootPane() );
		return window;
	}

	static JPanel buttonRow()
	{
		return Ui.trailing();
	}

	/** Monta el marco, ajusta el alto al contenido y abre. Escape cierra; Intro pulsa lo que tenga el foco. */
	static void show( JDialog window, JComponent content, JPanel buttons, int width, JComponent initialFocus )
	{
		JPanel frame = Ui.stack( 24, content, buttons );
		frame.setOpaque( true );
		frame.setBackground( DashboardTheme.PANEL_BACKGROUND );
		frame.setBorder( BorderFactory.createEmptyBorder( 24, 24, 20, 24 ) );
		frame.setSize( width, 10 );
		window.setContentPane( frame );
		fit( window, width );
		window.setLocationRelativeTo( window.getOwner() );
		window.getRootPane().registerKeyboardAction( event -> window.dispose(), KeyStroke.getKeyStroke( KeyEvent.VK_ESCAPE, 0 ),
				JComponent.WHEN_IN_FOCUSED_WINDOW );
		if( initialFocus instanceof UiButton button )
			window.getRootPane().setDefaultButton( button );
		if( initialFocus != null )
			SwingUtilities.invokeLater( initialFocus::requestFocusInWindow );
		window.setVisible( true );
	}

	/** Alto justo para lo que hay dentro: el texto parte lineas y su alto depende del ancho. */
	static void fit( JDialog window, int width )
	{
		Component frame = window.getContentPane();
		window.addNotify();
		frame.setSize( width, frame.getHeight() );
		layoutDeeply( (java.awt.Container) frame );
		Dimension size = new Dimension( width, frame.getPreferredSize().height );
		java.awt.Insets border = window.getInsets();
		window.setSize( size.width + border.left + border.right, size.height + border.top + border.bottom );
		window.validate();
	}

	private static void layoutDeeply( java.awt.Container container )
	{
		container.doLayout();
		for( Component child : container.getComponents() )
		{
			if( child instanceof java.awt.Container nested )
				layoutDeeply( nested );
		}
		container.invalidate();
	}

	private static Window owner()
	{
		Window active = KeyboardFocusManager.getCurrentKeyboardFocusManager().getActiveWindow();
		if( active != null && active.isShowing() )
			return active;
		for( Frame frame : Frame.getFrames() )
		{
			if( frame.isShowing() )
				return frame;
		}
		return null;
	}
}
