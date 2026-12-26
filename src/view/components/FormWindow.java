package view.components;

import static app.Texts.tr;

import view.dashboard.DashboardTheme;
import view.dashboard.DashboardTheme.ButtonKind;

import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JPanel;
import javax.swing.JTextArea;
import javax.swing.SwingWorker;
import java.awt.Component;
import java.awt.Font;
import java.util.concurrent.Callable;

/**
 * Ventana de formulario de Innotraz: campos con su rotulo, el error debajo y
 * los botones a la derecha.
 *
 * <p>La accion corre SIEMPRE en segundo plano: hablar con GitHub en el hilo de
 * la interfaz dejaba la aplicacion entera congelada hasta veinte segundos.
 * Mientras corre, el boton se bloquea; si falla, la ventana sigue abierta con el
 * motivo y lo escrito intacto.</p>
 */
public final class FormWindow
{
	private final JDialog window;
	private final JPanel fields = Ui.stack( 16 );
	private final JTextArea error = Ui.paragraph( "", DashboardTheme.STOP );
	private final JPanel buttons = Dialogs.buttonRow();
	private final UiButton cancel;
	private final UiButton action;
	private final String actionText;
	private final String title;
	private final String description;
	private int width = Dialogs.WIDTH;
	private JComponent firstField;

	public FormWindow( String title, String description, String actionText )
	{
		this.title = title;
		this.description = description;
		this.actionText = actionText;
		window = Dialogs.window( title );
		cancel = Ui.button( actionText == null ? tr( "Close" ) : tr( "Cancel" ), ButtonKind.SECONDARY, window::dispose );
		action = new UiButton( actionText == null ? "" : actionText, ButtonKind.PRIMARY );
		action.setVisible( actionText != null );
		error.setVisible( false );
	}

	public FormWindow wide()
	{
		width = 640;
		return this;
	}

	public FormWindow field( String label, JComponent input, String hint )
	{
		input.setFont( DashboardTheme.font( Font.PLAIN, DashboardTheme.BODY ) );
		JPanel field = Ui.stack( 6, Ui.caption( label ), input );
		if( hint != null )
			field.add( Ui.paragraph( hint, DashboardTheme.TEXT_MUTED ) );
		fields.add( field );
		if( firstField == null )
			firstField = input;
		return this;
	}

	public FormWindow body( Component component )
	{
		fields.add( component );
		return this;
	}

	/** Boton de mas, a la izquierda de «Cancelar»: abrir una pagina, por ejemplo. */
	public FormWindow extra( String text, Runnable run )
	{
		buttons.add( Ui.button( text, ButtonKind.QUIET, run ) );
		return this;
	}

	/**
	 * @param work corre en segundo plano y devuelve el motivo del fallo, o null si ha ido bien
	 * @param done corre en el hilo de la interfaz, con la ventana ya cerrada
	 */
	public FormWindow onAction( Callable<String> work, Runnable done )
	{
		action.addActionListener( event -> run( work, done ) );
		return this;
	}

	private void run( Callable<String> work, Runnable done )
	{
		showError( null );
		action.setEnabled( false );
		action.setText( tr( "Working…" ) );
		new SwingWorker<String, Void>()
		{
			@Override
			protected String doInBackground() throws Exception
			{
				return work.call();
			}

			@Override
			protected void done()
			{
				String failure;
				try
				{
					failure = get();
				}
				catch( Exception unexpected )
				{
					app.Log.event( "UI", "Fallo la accion de la ventana " + title, unexpected );
					failure = tr( "Something went wrong, try again." );
				}
				action.setEnabled( true );
				action.setText( actionText );
				// Si la persona cerro la ventana mientras tanto, no hay donde contar el fallo
				if( failure != null )
				{
					showError( failure );
					return;
				}
				window.dispose();
				if( done != null )
					done.run();
			}
		}.execute();
	}

	private void showError( String message )
	{
		error.setText( message == null ? "" : message );
		error.setVisible( message != null );
		if( window.isShowing() )
			Dialogs.fit( window, width );
	}

	/** Vuelve a ajustar el alto cuando el contenido cambia con la ventana abierta. */
	public void refit()
	{
		if( window.isShowing() )
			Dialogs.fit( window, width );
	}

	public void close()
	{
		window.dispose();
	}

	public void open()
	{
		JPanel content = Ui.stack( 16, Ui.title( title ) );
		if( description != null )
			content.add( Ui.paragraph( description, DashboardTheme.TEXT_MUTED ) );
		content.add( fields );
		content.add( error );
		buttons.add( cancel );
		buttons.add( action );
		window.getRootPane().setDefaultButton( action.isVisible() ? action : cancel );
		Dialogs.show( window, content, buttons, width, firstField == null ? cancel : firstField );
	}
}
