package view.dashboard;

import static app.Texts.tr;

import view.components.Status;
import view.components.Ui;
import view.components.UiButton;
import view.dashboard.DashboardTheme.ButtonKind;

import javax.swing.BorderFactory;
import javax.swing.DefaultListCellRenderer;
import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.SwingWorker;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Asistente compacto de dos pasos para aprovisionar un servidor: primero
 * loader + version, despues la aceptacion explicita de la EULA de Minecraft.
 *
 * El panel no descarga nada por su cuenta: la carga del catalogo y la del
 * instalador las delega el controlador en workers de fondo, para que Swing
 * nunca se congele mientras la red responde. Aqui solo vive el estado visual.
 */
public final class ForgeVersionWizard extends JPanel
{

	// ---- FASE 1 — Contratos de datos y estado -------------------------------

	/** Builds indexados por version de Minecraft, o comunes a todas (loaders de Fabric). */
	public record VersionCatalog( List<String> minecraftVersions, List<String> forgeVersions, boolean sharedBuilds )
	{
		public VersionCatalog {
			minecraftVersions = minecraftVersions == null ? List.of() : List.copyOf( minecraftVersions );
			forgeVersions = forgeVersions == null ? List.of() : List.copyOf( forgeVersions );
		}

		public VersionCatalog( List<String> minecraftVersions, List<String> forgeVersions )
		{
			this( minecraftVersions, forgeVersions, false );
		}
	}

	public record Selection( String loader, String minecraftVersion, String forgeVersion )
	{
	}

	@FunctionalInterface
	public interface CatalogLoader
	{
		VersionCatalog load( String loader ) throws Exception;
	}

	/** Primera opcion de cada desplegable: vale «sin elegir» y se lee en el idioma puesto. */
	private static final String NOT_CHOSEN = "";

	private final JComboBox<String> loaderSelect = new JComboBox<>( new String[]{"Forge", "Fabric"} );
	private final JComboBox<String> minecraftSelect = new JComboBox<>();
	private final JComboBox<String> forgeSelect = new JComboBox<>();
	private final JLabel statusLabel = Ui.dim( "" );
	private final JLabel title = Ui.title( tr( "New world" ) );
	private final JProgressBar progress = new JProgressBar();
	private final UiButton secondaryButton = new UiButton( tr( "Read it" ), ButtonKind.QUIET );
	private final UiButton cancelButton = new UiButton( tr( "Cancel" ), ButtonKind.SECONDARY );
	private final UiButton primaryButton = new UiButton( tr( "Create" ), ButtonKind.PRIMARY );
	private final Map<String, List<String>> forgeByMinecraft = new LinkedHashMap<>();
	private final Consumer<Selection> installAction;
	private Runnable primaryAction;
	private CatalogLoader catalogLoader;

	// ---- FASE 2 — Construccion de la UI -------------------------------------

	public ForgeVersionWizard( Path destination, Consumer<Selection> installAction, Runnable cancelAction )
	{
		this.installAction = Objects.requireNonNull( installAction, "installAction" );
		Objects.requireNonNull( cancelAction, "cancelAction" );

		setLayout( new BorderLayout() );
		setBackground( DashboardTheme.PANEL_BACKGROUND );
		setBorder( BorderFactory.createEmptyBorder( 24, 24, 20, 24 ) );
		setPreferredSize( new Dimension( 640, 320 ) );

		add( buildBody( destination ), BorderLayout.CENTER );
		add( buildFooter( cancelAction ), BorderLayout.SOUTH );
		configureSelectors();
		setBusy( true, tr( "Looking for versions…" ) );
	}

	private JPanel buildBody( Path destination )
	{
		// Absoluta y normalizada: hay que poder comprobar donde se va a escribir
		// antes de aceptar, sin «..» ni rutas relativas
		String destinationPath = destination.toAbsolutePath().normalize().toString();
		JLabel path = Ui.dim( tr( "It is created in {0}", destinationPath ) );
		path.setToolTipText( destinationPath );

		describe( minecraftSelect );
		describe( forgeSelect );
		JPanel selectors = Ui.columns( 16, new double[]{ -1, -1, -1 },
				field( tr( "Type" ), loaderSelect, tr( "Fabric is the lighter one" ) ),
				field( "Minecraft", minecraftSelect, " " ),
				field( tr( "Version of the loader" ), forgeSelect, " " ) );

		progress.setIndeterminate( true );
		progress.setBorderPainted( false );
		progress.setPreferredSize( new Dimension( 100, 3 ) );
		return Ui.stack( 16, title, path, selectors, statusLabel, progress );
	}

	private static JPanel field( String label, JComboBox<String> input, String helper )
	{
		return Ui.stack( 6, Ui.caption( label ), input, Ui.caption( helper ) );
	}

	private static void describe( JComboBox<String> select )
	{
		select.setRenderer( new DefaultListCellRenderer()
		{
			@Override
			public Component getListCellRendererComponent( JList<?> list, Object value, int index, boolean selected, boolean focused )
			{
				Object shown = value == null || NOT_CHOSEN.equals( value ) ? tr( "Choose" ) : value;
				return super.getListCellRendererComponent( list, shown, index, selected, focused );
			}
		} );
	}

	private JPanel buildFooter( Runnable cancelAction )
	{
		JPanel footer = Ui.trailing( secondaryButton, cancelButton, primaryButton );
		secondaryButton.setVisible( false );
		cancelButton.addActionListener( event -> cancelAction.run() );
		primaryButton.addActionListener( event ->
		{
			if( primaryAction != null )
				primaryAction.run();
		} );
		return footer;
	}

	// ---- FASE 3 — Carga del catalogo ----------------------------------------

	private void configureSelectors()
	{
		loaderSelect.addActionListener( event -> reloadCatalogForSelectedLoader() );
		minecraftSelect.addActionListener( event -> populateForgeVersions() );
		forgeSelect.addActionListener( event -> updateInstallAvailability() );
		primaryAction = () ->
		{
			Selection selection = selection();
			if( selection != null )
				installAction.accept( selection );
		};
	}

	public void loadCatalog( CatalogLoader loader )
	{
		catalogLoader = loader;
		reloadCatalogForSelectedLoader();
	}

	private void reloadCatalogForSelectedLoader()
	{
		if( catalogLoader == null )
			return;
		String loader = selectedLoader();
		setBusy( true, tr( "Looking for versions of {0}…", loader ) );
		new SwingWorker<VersionCatalog, Void>()
		{
			@Override
			protected VersionCatalog doInBackground() throws Exception
			{
				return catalogLoader.load( loader );
			}

			@Override
			protected void done()
			{
				try
				{
					// Un cambio de loader durante la carga invalida este resultado
					if( loader.equals( selectedLoader() ) )
						applyCatalog( get() );
				}
				catch( Exception failure )
				{
					showError( rootMessage( failure ) );
				}
			}
		}.execute();
	}

	void applyCatalog( VersionCatalog catalog )
	{
		forgeByMinecraft.clear();
		for( String minecraft : catalog.minecraftVersions() )
		{
			if( minecraft != null && !minecraft.startsWith( "Select " ) )
				forgeByMinecraft.putIfAbsent( minecraft, new ArrayList<>() );
		}
		for( String forge : catalog.forgeVersions() )
		{
			if( forge == null )
				continue;
			// Fabric publica un unico juego de loaders valido para cualquier version
			// del juego, asi que se replica entero en vez de intentar emparejarlo
			if( catalog.sharedBuilds() )
			{
				for( List<String> builds : forgeByMinecraft.values() )
					builds.add( forge );
				continue;
			}
			// Forge nombra sus builds "1.20.1-47.3.0": el prefijo antes del guion es la
			// version de Minecraft con la que casa. Sin guion no se puede emparejar
			if( !forge.contains( "-" ) )
				continue;
			String minecraft = forge.substring( 0, forge.indexOf( '-' ) );
			forgeByMinecraft.computeIfAbsent( minecraft, ignored -> new ArrayList<>() ).add( forge );
		}
		// Invertido para que lo mas nuevo quede arriba del desplegable
		List<String> minecraftVersions = new ArrayList<>( new LinkedHashSet<>( forgeByMinecraft.keySet() ) );
		Collections.reverse( minecraftVersions );
		minecraftSelect.removeAllItems();
		minecraftSelect.addItem( NOT_CHOSEN );
		minecraftVersions.forEach( minecraftSelect::addItem );
		forgeSelect.removeAllItems();
		forgeSelect.addItem( NOT_CHOSEN );
		setBusy( false, tr( "{0} versions of Minecraft to choose from", minecraftVersions.size() ) );
		updateInstallAvailability();
	}

	// ---- FASE 4 — Seleccion y disponibilidad del boton ----------------------

	private void populateForgeVersions()
	{
		forgeSelect.removeAllItems();
		forgeSelect.addItem( NOT_CHOSEN );
		Object selected = minecraftSelect.getSelectedItem();
		boolean knownMinecraftVersion = selected != null && forgeByMinecraft.containsKey( selected.toString() );
		if( knownMinecraftVersion )
		{
			List<String> versions = new ArrayList<>( forgeByMinecraft.get( selected.toString() ) );
			Collections.reverse( versions );
			versions.forEach( forgeSelect::addItem );
			forgeSelect.setEnabled( true );
			statusLabel.setText( tr( "{0} versions of {1} work with it. The newest is on top.", versions.size(), selectedLoader() ) );
		}
		else
		{
			// Sin version de Minecraft elegida no hay lista de builds que ofrecer
			forgeSelect.setEnabled( false );
		}
		updateInstallAvailability();
	}

	private void updateInstallAvailability()
	{
		// La barra indeterminada marca que hay una descarga viva: instalar encima
		// dejaria la carpeta a medias
		boolean catalogReady = !progress.isIndeterminate();
		primaryButton.setEnabled( catalogReady && selection() != null );
	}

	/** Par loader/version elegido, o null mientras siga habiendo un placeholder seleccionado. */
	public Selection selection()
	{
		Selection result = null;
		Object minecraft = minecraftSelect.getSelectedItem();
		Object forge = forgeSelect.getSelectedItem();
		boolean placeholderPending = NOT_CHOSEN.equals( minecraft ) || NOT_CHOSEN.equals( forge );
		if( minecraft != null && forge != null && !placeholderPending )
			result = new Selection( selectedLoader(), minecraft.toString(), forge.toString() );
		return result;
	}

	public String selectedLoader()
	{
		Object loader = loaderSelect.getSelectedItem();
		return loader == null ? "Forge" : loader.toString();
	}

	// ---- FASE 5 — Estados visibles: ocupado, error y paso de EULA -----------

	public void setBusy( boolean busy, String message )
	{
		loaderSelect.setEnabled( !busy );
		minecraftSelect.setEnabled( !busy && minecraftSelect.getItemCount() > 1 );
		forgeSelect.setEnabled( !busy && minecraftSelect.getSelectedIndex() > 0 );
		cancelButton.setEnabled( !busy );
		progress.setVisible( busy );
		progress.setIndeterminate( busy );
		statusLabel.setIcon( null );
		statusLabel.setForeground( DashboardTheme.TEXT_MUTED );
		statusLabel.setText( message );
		primaryButton.setEnabled( !busy && selection() != null );
	}

	public void showError( String message )
	{
		setBusy( false, message == null || message.isBlank() ? tr( "It could not be installed." ) : message );
		Ui.mark( statusLabel, Status.BAD, statusLabel.getText() );
	}

	/**
	 * Segundo paso: los selectores quedan bloqueados porque el servidor ya esta
	 * instalado en disco, y el boton principal pasa a ser la aceptacion explicita
	 * de la EULA. Se reemplazan los listeners del boton secundario en vez de
	 * añadirlos para que no se acumulen si se vuelve a entrar en este paso.
	 */
	public void showEulaStep( Runnable viewEula, Runnable acceptEula )
	{
		title.setText( tr( "Accept the Minecraft licence" ) );
		loaderSelect.setEnabled( false );
		minecraftSelect.setEnabled( false );
		forgeSelect.setEnabled( false );
		progress.setVisible( false );
		progress.setIndeterminate( false );
		Ui.mark( statusLabel, Status.OK, tr( "{0} is installed. Read the licence and accept it to open the world.", selectedLoader() ) );
		secondaryButton.setVisible( true );
		for( var listener : secondaryButton.getActionListeners() )
			secondaryButton.removeActionListener( listener );
		secondaryButton.addActionListener( event -> viewEula.run() );
		cancelButton.setEnabled( true );
		primaryButton.setText( tr( "Accept and open" ) );
		primaryButton.setEnabled( true );
		primaryAction = acceptEula;
		revalidate();
		repaint();
	}

	// ---- FASE 6 — Accesos para los tests y utilidades -----------------------

	JComboBox<String> loaderSelect()
	{
		return loaderSelect;
	}
	JComboBox<String> minecraftSelect()
	{
		return minecraftSelect;
	}
	JComboBox<String> forgeSelect()
	{
		return forgeSelect;
	}
	UiButton primaryButton()
	{
		return primaryButton;
	}
	JLabel statusLabel()
	{
		return statusLabel;
	}

	/**
	 * Mensaje de la causa mas profunda: SwingWorker envuelve todo en
	 * ExecutionException, y su getMessage() es el nombre de la clase interna, que
	 * al usuario no le dice nada.
	 */
	private static String rootMessage( Throwable failure )
	{
		Throwable root = failure;
		while( root.getCause() != null )
			root = root.getCause();
		String rootMessage = root.getMessage();
		return rootMessage == null ? tr( "It could not be installed." ) : rootMessage;
	}
}
