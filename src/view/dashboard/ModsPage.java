package view.dashboard;

import java.awt.Dimension;
import java.awt.Font;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

import javax.swing.BorderFactory;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.JProgressBar;
import javax.swing.JScrollPane;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.Timer;

import mods.ModCatalog;
import mods.ModException;
import mods.ModFolder;
import mods.WorldMods;
import view.dashboard.DashboardTheme.ButtonKind;
import view.components.Dialogs;
import view.components.FormWindow;
import view.components.Status;
import view.components.Ui;
import view.components.UiButton;

import static app.Texts.tr;

/**
 * Los mods del mundo abierto, en dos listas: los que lleva el mundo y los que
 * esta persona pone en su propio Minecraft.
 *
 * <p>Leer jars y hablar con Modrinth va siempre por {@link #work}: un solo hilo,
 * para que dos «Añadir» seguidos no se pisen la carpeta.</p>
 */
final class ModsPage extends JPanel
{
	/** Columnas de las dos listas: nombre, version, estado y «…». */
	private static final double[] COLUMNS = { 28, -3, -2, 170, 32 };
	private static final int SEARCH_DELAY = 400;

	/** Lo que hay en las carpetas en un momento; se lee entero fuera del hilo de la interfaz. */
	private record Loaded( WorldMods folders, List<ModFolder.Installed> world, List<ModFolder.Installed> own )
	{
	}

	private interface Change
	{
		String run() throws IOException;
	}

	private final java.util.function.Function<Path, String> rememberedVersion;
	private final Consumer<String> activity;
	private final ModCatalog.Progress transfer;
	private final ExecutorService work = Executors.newSingleThreadExecutor( task ->
	{
		Thread thread = new Thread( task, "endershare-mods" );
		thread.setDaemon( true );
		return thread;
	} );

	private Path world;
	/** Lo lee tambien el hilo de {@link #work}: un amigo puede abrir el mundo con la busqueda a la vista. */
	private volatile boolean worldIdle;
	private Loaded loaded;
	private Set<Path> outdated = Set.of();

	/**
	 * @param rememberedVersion la version de Minecraft que eligio para un mundo, o null
	 * @param transfer          la tira de progreso de la ventana; con nombre null se esconde
	 */
	ModsPage( java.util.function.Function<Path, String> rememberedVersion, Consumer<String> activity, ModCatalog.Progress transfer )
	{
		super( new view.components.Layouts.Stack( Ui.GAP ) );
		this.rememberedVersion = rememberedVersion;
		this.activity          = activity;
		this.transfer          = transfer;
		setOpaque( false );
	}

	// ---- FASE 1 — Que mundo y como esta ---------------------------------------

	/** Llega cada pocos segundos: solo se vuelve a pintar si cambia algo. */
	void follow( Path openWorld, boolean idle )
	{
		boolean other = !java.util.Objects.equals( world, openWorld );
		if( !other && idle == worldIdle )
			return;
		world     = openWorld;
		worldIdle = idle;
		if( other )
		{
			loaded   = null;
			outdated = Set.of();
		}
		paint();
	}

	/** Relee las carpetas: al entrar en la pagina y despues de cada cambio. */
	void reload()
	{
		Path asked = world;
		if( asked == null )
			return;
		work.execute( () ->
		{
			WorldMods folders = WorldMods.of( asked, rememberedVersion.apply( asked ) );
			Loaded now        = new Loaded( folders, folders.world().list(), folders.ownMods() );
			show( asked, now, null );
			if( folders.catalog() == null )
				return;
			try
			{
				Set<Path> newer = new java.util.HashSet<>( folders.catalog().outdated( now.world() ) );
				newer.addAll( folders.catalog().outdated( now.own() ) );
				show( asked, now, newer );
			}
			catch( IOException | RuntimeException offline )
			{
				// Sin internet la lista vale igual; solo no se sabe si hay versiones nuevas
			}
		} );
	}

	private void show( Path asked, Loaded now, Set<Path> newer )
	{
		SwingUtilities.invokeLater( () ->
		{
			if( !asked.equals( world ) )
				return;
			loaded = now;
			if( newer != null )
				outdated = newer;
			paint();
		} );
	}

	// ---- FASE 2 — Pintar ------------------------------------------------------

	void paint()
	{
		removeAll();
		if( loaded != null )
		{
			add( list( tr( "In the world" ), loaded.world(), loaded.folders().world(), true,
					worldIdle ? tr( "They travel with the world. They start working when it opens." )
							: tr( "Stop the world to change its mods." ) ) );
			boolean playable = loaded.folders().own() != null;
			add( list( tr( "Only yours" ), loaded.own(), loaded.folders().own(), false,
					playable ? tr( "They are only on this computer. They start working when you open Minecraft again." )
							: tr( "You have no Minecraft with mods for the version of this world." ) ) );
		}
		revalidate();
		repaint();
	}

	private JPanel list( String title, List<ModFolder.Installed> installed, ModFolder folder, boolean ofWorld, String note )
	{
		boolean changeable = folder != null && (!ofWorld || worldIdle);
		UiButton add       = Ui.button( tr( "Add" ), ButtonKind.SECONDARY, () -> openSearch( folder, ofWorld ) );
		add.setEnabled( changeable && loaded.folders().catalog() != null );
		JPanel about = Ui.padded( Ui.paragraph( note, DashboardTheme.TEXT_MUTED ) );
		about.setBorder( BorderFactory.createCompoundBorder( Ui.bottomLine(), about.getBorder() ) );
		JPanel block = Ui.block( new JLabel( title ), add, about );
		for( ModFolder.Installed one : installed )
			block.add( row( one, folder, changeable, ofWorld ) );
		return block;
	}

	private JPanel row( ModFolder.Installed installed, ModFolder folder, boolean changeable, boolean ofWorld )
	{
		boolean newer = installed.enabled() && outdated.contains( installed.file() );
		JLabel name   = DashboardTheme.label( installed.mod().name(), DashboardTheme.TEXT, DashboardTheme.BODY, Font.BOLD );
		JLabel version = Ui.dim( installed.mod().version().isBlank() ? "—" : installed.mod().version() );
		JLabel mark    = Ui.text( "" );
		Ui.mark( mark, !installed.enabled() ? Status.NONE : newer ? Status.WARN : Status.OK,
				!installed.enabled() ? tr( "Off" ) : newer ? tr( "New version" ) : tr( "Active" ) );
		name.setToolTipText( name.getText() );
		version.setToolTipText( version.getText() );

		UiButton more = Ui.menu( tr( "More actions" ), menu -> fillMenu( menu, installed, folder, newer, changeable, ofWorld ) );
		JLabel picture = ModIcons.label( name.getText(), 28, installed.file().toString(), () -> mods.ModJar.icon( installed.file() ) );
		JPanel row     = Ui.columns( 12, COLUMNS, picture, name, version, mark, more );
		row.setBorder( BorderFactory.createCompoundBorder( Ui.bottomLine(), BorderFactory.createEmptyBorder( 8, 16, 7, 8 ) ) );
		return row;
	}

	private void fillMenu( JPopupMenu menu, ModFolder.Installed installed, ModFolder folder, boolean newer, boolean changeable, boolean ofWorld )
	{
		String name = installed.mod().name();
		menu.add( Ui.item( tr( "See it on Modrinth" ), () -> work.execute( () -> browse( ModCatalog.pageOf( installed ) ) ) ) );
		menu.add( Ui.item( tr( "Look for it on CurseForge" ), () -> browse( ModCatalog.curseForge( name ) ) ) );
		if( !changeable )
			return;
		menu.addSeparator();
		if( newer )
			menu.add( Ui.item( tr( "Update" ), () -> change( ofWorld, () ->
			{
				boolean changed = loaded.folders().catalog().update( installed, folder, ( file, percent ) -> transfer.at( file, percent ) );
				return changed ? tr( "{0} updated", name ) : tr( "{0} was already up to date", name );
			} ) ) );
		menu.add( Ui.item( installed.enabled() ? tr( "Turn off" ) : tr( "Turn on" ), () -> change( ofWorld, () ->
		{
			folder.setEnabled( installed, !installed.enabled() );
			return installed.enabled() ? tr( "{0} turned off", name ) : tr( "{0} turned on", name );
		} ) ) );
		menu.addSeparator();
		menu.add( Ui.item( tr( "Remove" ), () ->
		{
			if( Dialogs.confirmDanger( tr( "Remove {0}?", name ), tr( "You can add it again whenever you want." ), tr( "Remove" ) ) )
				change( ofWorld, () ->
				{
					folder.remove( installed );
					return tr( "{0} removed", name );
				} );
		} ) ).setForeground( DashboardTheme.STOP );
	}

	/** Un cambio en la carpeta, y a releerla salga como salga. */
	private void change( boolean ofWorld, Change change )
	{
		work.execute( () ->
		{
			try
			{
				refuseIfOpen( ofWorld );
				String done = change.run();
				SwingUtilities.invokeLater( () -> activity.accept( done ) );
			}
			catch( IOException | RuntimeException refused )
			{
				app.Log.event( "MODS", "No se pudo cambiar un mod", refused );
				String reason = why( refused );
				SwingUtilities.invokeLater( () -> Dialogs.error( tr( "Nothing was changed" ), reason ) );
			}
			transfer.at( null, 0 );
			SwingUtilities.invokeLater( this::reload );
		} );
	}

	private void refuseIfOpen( boolean ofWorld ) throws ModException
	{
		if( ofWorld && !worldIdle )
			throw new ModException( tr( "Stop the world to change its mods." ) );
	}

	/** Lo nuestro ya viene escrito para la persona; lo del sistema (rutas, codigos) se queda en el registro. */
	private static String why( Exception failure )
	{
		if( failure instanceof ModException )
			return failure.getMessage();
		return failure instanceof java.nio.file.FileSystemException ? tr( "The file is in use. Close Minecraft and try again." )
				: tr( "Something went wrong, try again." );
	}

	// ---- FASE 3 — Buscar y añadir ----------------------------------------------

	private void openSearch( ModFolder folder, boolean ofWorld )
	{
		ModCatalog catalog = loaded.folders().catalog();
		JTextField text    = new JTextField();
		// Como las paginas: del ancho de la ventana, para que un resumen largo no se lleve el boton fuera
		JPanel results     = new MinecraftDashboard.DashboardPage();
		results.setLayout( new view.components.Layouts.Stack( 0 ) );
		results.setBackground( DashboardTheme.PANEL_BACKGROUND );
		JScrollPane scroll = Ui.scroll( results, DashboardTheme.PANEL_BACKGROUND );
		scroll.setPreferredSize( new Dimension( 560, 360 ) );
		scroll.setBorder( DashboardTheme.sectionBorder() );

		FormWindow window = new FormWindow( ofWorld ? tr( "Add a mod to the world" ) : tr( "Add a mod just for you" ), null, null ).wide()
				.field( tr( "Name of the mod" ), text, null ).body( scroll );
		Timer pause = new Timer( SEARCH_DELAY, event -> search( catalog, text, results, folder, ofWorld ) );
		pause.setRepeats( false );
		text.getDocument().addDocumentListener( new javax.swing.event.DocumentListener()
		{
			@Override
			public void insertUpdate( javax.swing.event.DocumentEvent event )
			{
				pause.restart();
			}

			@Override
			public void removeUpdate( javax.swing.event.DocumentEvent event )
			{
				pause.restart();
			}

			@Override
			public void changedUpdate( javax.swing.event.DocumentEvent event )
			{
			}
		} );
		// Enter busca ya, en vez de cerrar la ventana
		text.addActionListener( event -> pause.restart() );
		search( catalog, text, results, folder, ofWorld );
		window.open();
	}

	private void search( ModCatalog catalog, JTextField text, JPanel results, ModFolder folder, boolean ofWorld )
	{
		String asked = text.getText().trim();
		work.execute( () ->
		{
			List<ModCatalog.Result> found = List.of();
			String problem                = null;
			try
			{
				found = catalog.search( asked, ofWorld );
			}
			catch( IOException | RuntimeException offline )
			{
				problem = why( offline );
			}
			boolean failed                = problem != null;
			List<ModCatalog.Result> shown = found;
			String note                   = problem != null ? problem : found.isEmpty() ? tr( "No mod with that name works with this world." ) : null;
			SwingUtilities.invokeLater( () ->
			{
				// Mientras se buscaba ha seguido escribiendo: ya viene otra respuesta
				if( !asked.equals( text.getText().trim() ) )
					return;
				results.removeAll();
				if( failed )
					results.add( Ui.padded( Ui.columns( 12, new double[]{ -1, 0 }, Ui.dim( note ), Ui.button( tr( "Try again" ), ButtonKind.SECONDARY,
							() -> search( catalog, text, results, folder, ofWorld ) ) ) ) );
				else if( note != null )
					results.add( Ui.padded( Ui.paragraph( note, DashboardTheme.TEXT_MUTED ) ) );
				for( ModCatalog.Result result : shown )
					results.add( resultRow( catalog, result, folder, ofWorld ) );
				results.revalidate();
				results.repaint();
			} );
		} );
	}

	private JPanel resultRow( ModCatalog catalog, ModCatalog.Result result, ModFolder folder, boolean ofWorld )
	{
		JLabel name    = DashboardTheme.label( result.title(), DashboardTheme.TEXT, DashboardTheme.BODY, Font.BOLD );
		JLabel summary = Ui.caption( ofWorld && result.everyone() ? tr( "Everyone who plays has to add it too. {0}", result.summary() ) : result.summary() );
		summary.setToolTipText( result.summary() );
		UiButton add = new UiButton( tr( "Add" ), ButtonKind.SECONDARY );
		JProgressBar bar = new JProgressBar( 0, 100 );
		bar.setPreferredSize( new Dimension( 10, 4 ) );
		bar.setBorderPainted( false );
		bar.setVisible( false );
		add.addActionListener( event ->
		{
			add.setEnabled( false );
			add.setText( tr( "Adding…" ) );
			bar.setIndeterminate( true );
			bar.setVisible( true );
			work.execute( () -> install( catalog, result, folder, ofWorld, add, summary, bar ) );
		} );
		UiButton more = Ui.menu( tr( "More actions" ), menu ->
		{
			menu.add( Ui.item( tr( "See it on Modrinth" ), () -> browse( ModCatalog.pageOf( result.id() ) ) ) );
			menu.add( Ui.item( tr( "Look for it on CurseForge" ), () -> browse( ModCatalog.curseForge( result.title() ) ) ) );
		} );
		JLabel picture = ModIcons.label( result.title(), 36, result.icon(), () -> ModIcons.download( result.icon() ) );
		JPanel row     = Ui.columns( 12, new double[]{ 36, -1, 100, 32 }, picture, Ui.stack( 3, name, summary, bar ), add, more );
		row.setBorder( BorderFactory.createCompoundBorder( Ui.bottomLine(), BorderFactory.createEmptyBorder( 9, 14, 9, 14 ) ) );
		return row;
	}

	private void install( ModCatalog catalog, ModCatalog.Result result, ModFolder folder, boolean ofWorld, UiButton add, JLabel summary, JProgressBar bar )
	{
		String failure = null;
		try
		{
			refuseIfOpen( ofWorld );
			List<String> names = catalog.install( result.id(), folder, ( file, percent ) -> SwingUtilities.invokeLater( () ->
			{
				bar.setIndeterminate( false );
				bar.setValue( percent );
				summary.setText( tr( "Downloading, {0} %", percent ) );
			} ) );
			SwingUtilities.invokeLater( () -> activity.accept( tr( "Added: {0}", String.join( ", ", names ) ) ) );
		}
		catch( IOException | RuntimeException refused )
		{
			app.Log.event( "MODS", "No se pudo poner " + result.title(), refused );
			failure = why( refused );
		}
		String reason = failure;
		SwingUtilities.invokeLater( () ->
		{
			bar.setVisible( false );
			summary.setText( reason == null ? result.summary() : reason );
			add.setText( reason == null ? tr( "Added" ) : tr( "Add" ) );
			add.setEnabled( reason != null );
			if( reason != null )
			{
				summary.setToolTipText( reason );
				summary.setForeground( DashboardTheme.STOP );
			}
			reload();
		} );
	}

	private static void browse( String address )
	{
		try
		{
			java.awt.Desktop.getDesktop().browse( java.net.URI.create( address ) );
		}
		catch( IOException | RuntimeException noBrowser )
		{
			app.Log.event( "MODS", "No se pudo abrir " + address, noBrowser );
		}
	}
}
