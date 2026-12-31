package view;

import static app.Texts.lazy;
import static app.Texts.tr;

import java.awt.EventQueue;
import java.awt.Image;
import java.awt.Toolkit;

import javax.swing.JFrame;
import javax.swing.JPanel;
import javax.swing.JTextArea;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;

import app.UiSettings;
import app.WorldHealth;
import cloud.CloudStorageProvider;
import cloud.ZipUtils;
import cloud.google.GoogleDriveCloudProvider;
import jgit.GitUtils;
import jgit.HostLock;
import jgit.TokenStore;
import minecraftServerManagement.FabricInstaller;
import minecraftServerManagement.ForgeUtils;
import minecraftServerManagement.LoaderKind;
import playit.PlayitAgentFile;
import playit.PlayitTunnel;
import minecraftServerManagement.PlayerPresenceTracker;
import minecraftServerManagement.WorldImportService;
import vpn.DiscoveryResponder;
import vpn.NetworkDiscoverClient;

import java.awt.BorderLayout;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.Desktop;

import javax.swing.ImageIcon;
import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.filechooser.FileNameExtensionFilter;

import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;

import view.components.Dialogs;
import view.dashboard.DashboardTheme;
import view.dashboard.DashboardTheme.ButtonKind;
import view.dashboard.MinecraftDashboard;
import view.dashboard.MinecraftDashboard.Kind;
import view.dashboard.ForgeVersionWizard;
import view.dashboard.MinecraftDashboard.Phase;

/**
 * Ventana principal y controlador de la aplicacion: es quien conoce a la vez el
 * servidor de Minecraft, el proveedor de nube y el dashboard, y quien traduce
 * entre ellos.
 *
 * Flujo: el dashboard nunca actua por su cuenta, emite intenciones por
 * {@link MinecraftDashboard.Actions} y esta clase las ejecuta; al reves,
 * {@link #refreshDashboardState()} recompone un State completo y lo empuja a la
 * vista. Todo el trabajo lento (red, git, arranque de Forge) va a hilos con
 * nombre propio, y solo se vuelve al EDT para tocar Swing.
 *
 * Decision heredada: el estado del servidor vive en campos estaticos publicos
 * porque GitUtils, ZipUtils y CustomCommands los leen directamente. Cambiar eso
 * es una refactorizacion aparte, no de estilo.
 */
public final class MainFrame
{

	// ---- FASE 1 — Estado global y componentes de menu ------------------------

	private static JTextArea consoleArea = null;
	private static Thread consoleThread = null;

	/** Boton de arrancar y parar; el comando \\restart de dentro del juego lo pulsa. */
	public static JButton turnOnOffBtn = null;
	public static String networkName = null;
	public static int actualServerPort = 0;
	public static DiscoveryResponder responder = null;
	public static JPanel contentPane = null;
	public static final Path CLOUD_PROVIDER_IN_USE_PATH = app.AppPaths.dataFile( "cloudProviderInUse.properties" );
	public static File serverOpenedDirectory = null;
	public static BufferedWriter serverWriter = null;
	public static Process serverProcess = null;
	public static boolean serverIsOn = false;
	public static CloudStorageProvider cloudProvider = null;
	public static String cloudProviderInUse = "noCloudProvider";
	public static MainFrame window = null;
	private static PlayitTunnel activePlayitTunnel = null;

	private JFrame frame;
	private MinecraftDashboard dashboard;
	private volatile Phase dashboardPhase = Phase.NO_SERVER;
	// Mensajes que se resuelven al pintarlos: duran horas y cambian con el idioma
	private volatile Object dashboardPhaseDetail = "";
	private volatile Object dashboardError = "";
	/** Quien tiene el mundo abierto en otro ordenador, y por donde se entra. */
	private volatile String remoteHostName = null;
	private volatile String remoteHostAddress = null;
	/** Direccion con la que esta maquina se anuncia cuando el host somos nosotros. */
	private volatile String ownAddress = null;
	private volatile String syncState = "NOT CONFIGURED";
	private final PlayerPresenceTracker playerPresence = new PlayerPresenceTracker();
	private final AtomicBoolean privateBackupSetupInProgress = new AtomicBoolean( false );
	private final AtomicBoolean closeInProgress = new AtomicBoolean( false );
	/** Alguien esta ya cerrando el server: el que llegue despues (un segundo clic, el aviso de que el proceso murio) no repite. */
	private final AtomicBoolean stopInProgress = new AtomicBoolean( false );
	/** Desde el clic de arrancar hasta que el proceso esta en marcha: nadie mas arranca ni cambia de mundo. */
	private final AtomicBoolean startInProgress = new AtomicBoolean( false );
	/** Lo que hay que hacer cuando acabe la parada en curso. */
	private volatile boolean closeAfterStop = false;
	private volatile boolean restartAfterStop = false;
	private volatile Path lastAutomaticBackupAttempt;
	private volatile String activeHostLockRepo = null;
	private javax.swing.Timer playerRefreshTimer;

	// ---- FASE 2 — Arranque y cierre de la aplicacion -------------------------

	/** Punto de entrada: tema del sistema y construccion de la ventana en el EDT. */
	public static void main( String[] args )
	{

		// Un Error (quedarse sin memoria empaquetando un mundo, por ejemplo) no es
		// Exception: se escapa de todos los catch, mata el hilo en silencio y deja el
		// panel eternamente en SYNCING. Aqui al menos queda registrado
		Thread.setDefaultUncaughtExceptionHandler( ( deadThread, failure ) ->
		{
			app.Log.event( "UNCAUGHT", "El hilo " + deadThread.getName() + " murio sin recogerlo nadie", failure );
			WorldHealth.current().raise( WorldHealth.Kind.INSIDE, WorldHealth.Severity.WARNING, WorldHealth.Remedy.COPY_REPORT,
					() -> tr( "Something went wrong inside Endershare. Copy the report and send it to whoever looks after it." ) );
		} );

		ThemeManager.setupSystemTheme();

		EventQueue.invokeLater( new Runnable()
		{
			public void run()
			{
				try
				{
					window = new MainFrame();
					window.frame.setVisible( true );
					window.checkForUpdatesAsync();
				}
				catch( Exception startupFailure )
				{
					// Si la ventana no llega a construirse no hay UI donde avisar: la traza
					// en consola es la unica pista que le queda a quien reporte el fallo
					app.Log.event( "UI", "La ventana principal no pudo construirse", startupFailure );
				}
			}
		} );
	}

	public MainFrame()
	{
		initialize();
		configurePlayerPolling();
		installShutdownCleanup();
		WorldHealth.current().listen( this::refreshDashboardState );
		startWorldStatusScanner();
	}

	// ---- Escaner de mundos suscritos ---------------------------------------

	private app.WorldStatusScanner worldStatusScanner;
	private jgit.WorldDiscovery worldDiscovery;
	private link.LinkSeeker linkSeeker;

	/**
	 * Arranca el escaner que vigila el candado de todos los mundos del tablero:
	 * los suscritos y los de los servers locales recientes. El listener guarda
	 * la foto; la interfaz la consume cuando repinta.
	 */
	private void startWorldStatusScanner()
	{
		worldStatusScanner = new app.WorldStatusScanner(
				this::watchedWorldRepos,
				jgit.HostLock::readStatus,
				// Cada foto nueva repinta las tarjetas de mundos; el skip-if-equal del
				// dashboard descarta los refrescos sin cambios reales
				status -> SwingUtilities.invokeLater( this::refreshDashboardState ) );
		worldStatusScanner.setTransitionListener( this::announceWorldTransition );
		// El progreso de clone/pull/push viaja del hilo de trabajo a la franja
		// de abajo a la derecha; Swing solo se toca desde el EDT
		app.TransferProgress.setListener( snapshot -> SwingUtilities.invokeLater( () ->
		{
			if( dashboard != null )
				dashboard.showTransferProgress( snapshot.title(), snapshot.detail(), snapshot.percent(), snapshot.active() );
		} ) );
		worldStatusScanner.setWantToPlayListener( this::onWantToPlay );
		worldStatusScanner.start();
		// Los mundos a los que se tiene acceso en GitHub (propios, compartidos e
		// invitaciones) aparecen solos en el tablero; el escaner los recoge en su
		// siguiente tick porque watchedWorldRepos() los incluye
		worldDiscovery = new jgit.WorldDiscovery( TokenStore::sessionIsOpened,
				() -> SwingUtilities.invokeLater( this::refreshDashboardState ) );
		worldDiscovery.start();
		startLinkSeeker();
	}

	/**
	 * Buscador permanente del canal endershare-link (WebSocket en el puerto del
	 * juego): la app lo busca aunque el server este cerrado y se conecta sola
	 * en cuanto alguien levanta el mundo. La UI vive en la pagina Network.
	 */
	private void startLinkSeeker()
	{
		link.LinkSeeker.Ui ui = new link.LinkSeeker.Ui()
		{
			@Override
			public void status( String world, boolean readOnly )
			{
				SwingUtilities.invokeLater( () ->
				{
					if( dashboard != null )
						dashboard.linkStatus( world, readOnly );
				} );
			}

			@Override
			public void peers( String line )
			{
				SwingUtilities.invokeLater( () ->
				{
					if( dashboard != null )
						dashboard.linkPeers( line );
				} );
			}

			@Override
			public void players( String line )
			{
				SwingUtilities.invokeLater( () ->
				{
					if( dashboard != null )
						dashboard.linkPlayers( line );
				} );
			}

			@Override
			public void chat( String line )
			{
				SwingUtilities.invokeLater( () ->
				{
					if( dashboard != null )
						dashboard.linkChatAppend( line );
				} );
			}
		};
		linkSeeker = new link.LinkSeeker(
				() -> worldStatusScanner == null ? java.util.Map.of() : worldStatusScanner.snapshot(),
				() -> serverIsOn && actualServerPort > 0 ? "localhost:" + actualServerPort : null,
				() -> serverOpenedDirectory,
				MainFrame::quietNickname,
				ui );
		linkSeeker.start();
	}

	/**
	 * Otro peer pulso WANT TO PLAY en un mundo del tablero (llega por el fichero
	 * de hosting). Los arranques/paradas de host ya se notifican via transiciones
	 * del candado; aqui solo el "quiero jugar", y solo si es reciente.
	 */
	private void onWantToPlay( String repoFullName, HostLock.WantToPlay want )
	{
		String me = quietNickname();
		if( me != null && me.equalsIgnoreCase( want.nick() ) )
			return;
		if( want.at() == null || want.at().isBefore( java.time.Instant.now().minusSeconds( 10 * 60 ) ) )
			return;
		String world = repoFullName.contains( "/" ) ? repoFullName.substring( repoFullName.indexOf( '/' ) + 1 ) : repoFullName;
		String message = tr( "{0} wants to play {1}", want.nick(), world );
		app.Notifier.notifyWorldEvent( "Endershare", message );
		appendDashboardActivity( message );
	}

	/**
	 * Notificacion de escritorio cuando un mundo del tablero cambia de verdad:
	 * alguien empieza a hostear, lo deja libre o el host cambia de manos. Lo que
	 * hosteas tu no se anuncia: ya lo estas viendo.
	 */
	private void announceWorldTransition( app.WorldStatusScanner.Transition change )
	{
		app.WorldStatusScanner.WorldStatus was = change.previous();
		app.WorldStatusScanner.WorldStatus now = change.current();
		if( now.mine() || was.mine() )
			return;
		String world = now.repoFullName().contains( "/" )
				? now.repoFullName().substring( now.repoFullName().indexOf( '/' ) + 1 )
				: now.repoFullName();
		String message = null;
		if( !was.hosted() && now.hosted() )
		{
			String address = now.details() == null ? null : now.details().tunnelAddress();
			message = address == null || address.isBlank()
					? tr( "{0} has opened {1}", now.hostNickname(), world )
					: tr( "{0} has opened {1}: {2}", now.hostNickname(), world, address );
		}
		else if( was.hosted() && !now.hosted() )
		{
			message = tr( "{0} is free", world );
		}
		else if( now.hosted() )
		{
			message = tr( "{0} now has {1} open", now.hostNickname(), world );
		}
		if( message != null )
		{
			app.Notifier.notifyWorldEvent( "Endershare", message );
			appendDashboardActivity( message );
		}
	}

	/** Todos los repos que el tablero multi-server vigila: suscritos + descubiertos + servers locales recientes. */
	private java.util.List<String> watchedWorldRepos()
	{
		java.util.LinkedHashSet<String> repos = new java.util.LinkedHashSet<>( app.WorldSubscriptions.all( quietNickname() ) );
		for( jgit.WorldDiscovery.World world : discoveredWorlds() )
			repos.add( world.repoFullName() );
		for( MinecraftDashboard.ServerEntry entry : readRecentServers() )
		{
			String repo = repoFullNameForPath( entry.path() );
			if( repo != null )
				repos.add( repo );
		}
		return new java.util.ArrayList<>( repos );
	}

	private java.util.List<jgit.WorldDiscovery.World> discoveredWorlds()
	{
		return worldDiscovery == null ? java.util.List.of() : worldDiscovery.snapshot().worlds();
	}

	private java.util.List<jgit.WorldDiscovery.Invitation> pendingInvitations()
	{
		return worldDiscovery == null ? java.util.List.of() : worldDiscovery.snapshot().invitations();
	}

	/** Nickname de la sesion abierta o null, sin dialogos: apto para hilos de fondo. */
	private static String quietNickname()
	{
		String result = null;
		try
		{
			result = TokenStore.getSavedUserData().get( "nickname" );
		}
		catch( Exception noSession )
		{
			// Sin sesion no hay mundos que vigilar: el escaner queda en vacio
		}
		return result;
	}

	/**
	 * Limpieza de ultimo recurso ante un kill, un cierre forzado o el apagado del
	 * sistema: sin esto el proceso hijo de Forge sigue vivo huerfano y el mundo
	 * queda marcado como hosteado por nosotros (incidente real).
	 *
	 * SIGKILL y un corte de corriente se saltan igualmente este gancho; para esos
	 * casos la red de seguridad es que el server apagado deja de contestar y el
	 * candado se puede relevar.
	 */
	private void installShutdownCleanup()
	{
		Runtime.getRuntime().addShutdownHook( new Thread( () ->
		{
			// Lo primero: que el vigilante no tome este cierre por una caida y empiece
			// una copia que se cortaria a medias
			stopInProgress.set( true );
			Process server = serverProcess;
			if( server == null || !server.isAlive() )
				return;
			// Forge arranca con un script: el juego es un hijo suyo, y matar solo al
			// script lo dejaba vivo y sin dueño
			List<ProcessHandle> game = new ArrayList<>( server.descendants().toList() );
			game.add( server.toHandle() );
			ForgeUtils.sendCommand( "stop", server, serverWriter );
			if( !allEnded( game, 20 ) )
			{
				game.forEach( ProcessHandle::destroy );
				allEnded( game, 10 );
			}
			// El mundo NO se libera: lo jugado aun no esta en GitHub, y otro lo abriria
			// sobre la copia vieja. Al volver a abrirlo aqui se copia y sigue
		}, "endershare-shutdown-cleanup" ) );
	}

	private static boolean allEnded( List<ProcessHandle> processes, int seconds )
	{
		try
		{
			java.util.concurrent.CompletableFuture.allOf( processes.stream().map( ProcessHandle::onExit )
					.toArray( java.util.concurrent.CompletableFuture[]::new ) ).get( seconds, java.util.concurrent.TimeUnit.SECONDS );
			return true;
		}
		catch( InterruptedException interrupted )
		{
			Thread.currentThread().interrupt();
		}
		catch( java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException stillAlive )
		{
			// Quien llama decide si insiste
		}
		return false;
	}

	// ---- FASE 3 — Construccion de la ventana ---------------------------------

	/** Monta la ventana, el tablero y el ultimo servidor abierto. */
	private void initialize()
	{
		checkIfExistsDataFolder();
		networkName = ForgeUtils.getNetworkName();
		if( ZipUtils.existsDirectory( app.AppPaths.dataFile( "google_tokens/StoredCredential" ) ) )
		{
			cloudProvider = new GoogleDriveCloudProvider();
			cloudProvider.authenticate();
		}
		cloudProviderInUse = ZipUtils.getDataFromPropertiesFile( "cloudProviderInUse", CLOUD_PROVIDER_IN_USE_PATH );

		frame = new JFrame();
		Dimension screen = Toolkit.getDefaultToolkit().getScreenSize();
		int frameWidth = 1280;
		int frameHeight = 800;
		frame.setBounds( (screen.width - frameWidth) / 2, (screen.height - frameHeight) / 2, frameWidth, frameHeight );
		frame.setMinimumSize( new Dimension( 1000, 640 ) );
		frame.getContentPane().setBackground( DashboardTheme.APP_BACKGROUND );
		frame.setDefaultCloseOperation( JFrame.DO_NOTHING_ON_CLOSE );

		List<Image> icons = List.of(
				new ImageIcon( MainFrame.class.getResource( "/icons/EndershareIcon-16.png" ) ).getImage(),
				new ImageIcon( MainFrame.class.getResource( "/icons/EndershareIcon-32.png" ) ).getImage(),
				new ImageIcon( MainFrame.class.getResource( "/icons/EndershareIcon-64.png" ) ).getImage() );
		frame.setIconImages( icons );
		frame.setTitle( "Endershare" );
		DashboardTheme.matchTitleBar( frame.getRootPane() );

		// DO_NOTHING_ON_CLOSE arriba + este listener: la X no puede cerrar la ventana
		// de golpe, tiene que pasar por el guardado y la liberacion del lock
		frame.addWindowListener( new WindowAdapter()
		{
			@Override
			public void windowClosing( WindowEvent closing )
			{
				saveAndClose();
			}
		} );

		// Cmd+Q no pasa por la X: sin esto el mundo se cerraba sin copiar
		if( Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported( Desktop.Action.APP_QUIT_HANDLER ) )
		{
			Desktop.getDesktop().setQuitHandler( ( event, response ) ->
			{
				response.cancelQuit();
				SwingUtilities.invokeLater( this::saveAndClose );
			} );
		}

		contentPane = new JPanel( new BorderLayout() );
		contentPane.setBackground( DashboardTheme.APP_BACKGROUND );
		dashboard = createDashboard();
		dashboard.showAutoSave( GitUtils.getSavedAutoSaveInteval() );
		contentPane.add( dashboard, BorderLayout.CENTER );
		openServerOptions( contentPane );
		frame.getContentPane().add( contentPane );
	}

	/** Carpeta elegida por la persona, o null si cancela. */
	private File chooseFolder( String title )
	{
		JFileChooser chooser = new JFileChooser();
		chooser.setDialogTitle( title );
		chooser.setFileSelectionMode( JFileChooser.DIRECTORIES_ONLY );
		boolean approved = chooser.showDialog( frame, tr( "Choose" ) ) == JFileChooser.APPROVE_OPTION;
		return approved ? chooser.getSelectedFile() : null;
	}

	private void createServerInChosenFolder()
	{
		File destination = chooseFolder( tr( "Choose an empty folder for the new world" ) );
		if( destination == null )
			return;
		String[] children = destination.list();
		if( !destination.isDirectory() || children == null || children.length != 0 )
			showError( tr( "The folder is not empty" ), tr( "Choose an empty folder for the new world." ) );
		else
			showForgeVersionWizard( destination.toPath() );
	}

	private void signIntoGitHub()
	{
		GitWindows.signIntoGitHubWnd( () ->
		{
			selectGitHubProvider();
			if( serverOpenedDirectory != null )
			{
				lastAutomaticBackupAttempt = null;
				configurePrivateBackupAsync( false );
			}
			// Con el mundo en marcha, lo que esperaba a la sesion era la copia
			if( serverIsOn )
				GitUtils.copyNow();
			if( worldDiscovery != null )
				worldDiscovery.refreshNow();
			refreshDashboardState();
		} );
	}

	private void changeLanguage( UiSettings.Language language )
	{
		UiSettings.setLanguage( language );
		ThemeManager.applyLanguageToSwing();
		dashboard.retranslate();
		refreshDashboardState();
	}

	private void changeTheme( UiSettings.Theme theme )
	{
		UiSettings.setTheme( theme );
		DashboardTheme.apply( theme );
		DashboardTheme.matchTitleBar( frame.getRootPane() );
	}

	// ---- FASE 4 — Aprovisionamiento: wizard de Forge/Fabric ------------------

	/**
	 * Abre el asistente de creacion. El array de una posicion es el rodeo para la
	 * dependencia circular: la accion de instalar necesita el wizard, que todavia
	 * no existe cuando se construye esa misma accion.
	 */
	private void showForgeVersionWizard( Path destination )
	{
		JDialog dialog = new JDialog( frame, tr( "New world" ), true );
		dialog.setDefaultCloseOperation( JDialog.DO_NOTHING_ON_CLOSE );
		dialog.setResizable( false );
		ForgeVersionWizard[] wizardReference = new ForgeVersionWizard[1];
		ForgeVersionWizard wizard = new ForgeVersionWizard( destination,
				selection -> installForgeFromWizard( dialog, wizardReference[0], destination, selection ),
				dialog::dispose );
		wizardReference[0] = wizard;
		DashboardTheme.matchTitleBar( dialog.getRootPane() );
		dialog.setContentPane( wizard );
		dialog.pack();
		dialog.setLocationRelativeTo( frame );
		wizard.loadCatalog( loader ->
		{
			if( "Fabric".equals( loader ) )
			{
				FabricInstaller.Catalog catalog = FabricInstaller.loadCatalogChecked();
				// El wizard invierte las listas para mostrar lo nuevo primero; la
				// meta API de Fabric ya viene nuevo-primero, asi que se compensa
				List<String> gameVersions = new java.util.ArrayList<>( catalog.gameVersions() );
				List<String> loaderVersions = new java.util.ArrayList<>( catalog.loaderVersions() );
				java.util.Collections.reverse( gameVersions );
				java.util.Collections.reverse( loaderVersions );
				return new ForgeVersionWizard.VersionCatalog( gameVersions, loaderVersions, true );
			}
			String metadata = ForgeUtils.downloadForgeMetadataChecked();
			List<String> forgeVersions = ForgeUtils.getForgeVersionsList( metadata );
			if( forgeVersions.isEmpty() )
				throw new IOException( tr( "Forge returned an empty version catalogue." ) );
			return new ForgeVersionWizard.VersionCatalog(
					ForgeUtils.getMinecraftVersionsList( metadata ), forgeVersions );
		} );
		dialog.setVisible( true );
	}

	private void installForgeFromWizard( JDialog dialog, ForgeVersionWizard wizard, Path destination,
			ForgeVersionWizard.Selection selection )
	{
		wizard.setBusy( true, tr( "Downloading {0} {1}…", selection.loader(), selection.forgeVersion() ) );
		new SwingWorker<Void, String>()
		{
			@Override
			protected Void doInBackground() throws Exception
			{
				if( "Fabric".equals( selection.loader() ) )
				{
					publish( tr( "Downloading the server…" ) );
					FabricInstaller.installServerChecked( destination, selection.minecraftVersion(), selection.forgeVersion() );
				}
				else
				{
					Path installer = ForgeUtils.downloadForgeInstallerChecked( selection.forgeVersion() );
					publish( tr( "Installing the server…" ) );
					ForgeUtils.installForgeServerChecked( installer, destination );
				}
				if( !ForgeUtils.hasServerStartupCommand( destination ) )
				{
					throw new IOException( tr( "{0} finished, but there is nothing to start the server with.", selection.loader() ) );
				}
				return null;
			}

			@Override
			protected void process( List<String> messages )
			{
				if( !messages.isEmpty() )
					wizard.setBusy( true, messages.get( messages.size() - 1 ) );
			}

			@Override
			protected void done()
			{
				try
				{
					get();
					wizard.showEulaStep(
							() -> ForgeUtils.openURL( "https://aka.ms/MinecraftEULA" ),
							() ->
							{
								if( !ForgeUtils.acceptEULA( destination ) )
								{
									wizard.showError( tr( "The acceptance could not be saved. Check the folder permissions." ) );
									return;
								}
								dialog.dispose();
								openKnownServer( destination.toAbsolutePath().toString() );
							} );
				}
				catch( Exception installFailure )
				{
					// SwingWorker envuelve la excepcion real en ExecutionException: al usuario
					// hay que enseñarle la causa de fondo, no el envoltorio
					Throwable root = installFailure;
					while( root.getCause() != null )
						root = root.getCause();
					wizard.showError( root.getMessage() );
				}
			}
		}.execute();
	}

	// ---- FASE 5 — Puente entre el dashboard y el controlador -----------------

	/** Cablea cada intencion del dashboard con la operacion real de esta clase. */
	private MinecraftDashboard createDashboard()
	{
		return new MinecraftDashboard( new MinecraftDashboard.Actions()
		{
			@Override
			public void createServer()
			{
				createServerInChosenFolder();
			}
			@Override
			public void openServer()
			{
				File folder = chooseFolder( tr( "Choose the server folder" ) );
				if( folder != null )
					openKnownServer( folder.getAbsolutePath() );
			}
			@Override
			public void selectServer( String path )
			{
				openKnownServer( path );
			}
			@Override
			public void playWorld( MinecraftDashboard.ServerEntry entry )
			{
				playWorldInOneGo( entry );
			}
			@Override
			public void hideWorld( MinecraftDashboard.ServerEntry entry )
			{
				app.HiddenWorlds.hide( entry.path() );
				refreshDashboardState();
			}
			@Override
			public void showHiddenWorlds()
			{
				app.HiddenWorlds.showAll();
				refreshDashboardState();
			}
			@Override
			public void wantToPlay( MinecraftDashboard.ServerEntry entry )
			{
				new Thread( () ->
				{
					String repo = entry.remoteOnly() ? entry.path() : repoFullNameForPath( entry.path() );
					if( repo != null && HostLock.wantToPlay( repo ) )
						appendDashboardActivity( tr( "The others will be told you want to play {0}", entry.name() ) );
					else
						Dialogs.error( tr( "They could not be told" ), tr( "GitHub did not answer. Try again in a moment." ) );
				}, "endershare-want-to-play" ).start();
			}
			@Override
			public void acceptInvitation( MinecraftDashboard.ServerEntry entry )
			{
				if( entry.invitationId() == null )
					return;
				new Thread( () ->
				{
					boolean accepted = GitUtils.acceptInvitationById( entry.invitationId() );
					SwingUtilities.invokeLater( () ->
					{
						if( accepted )
						{
							GitUtils.saveRepoJoined( entry.path() );
							app.WorldSubscriptions.subscribe( quietNickname(), entry.path() );
							appendDashboardActivity( tr( "Invitation accepted: {0} is now one of your worlds", entry.name() ) );
							if( worldDiscovery != null )
								worldDiscovery.refreshNow();
							if( worldStatusScanner != null )
								worldStatusScanner.refreshNow();
							refreshDashboardState();
						}
						else
						{
							showError( tr( "The invitation could not be accepted" ),
									tr( "It may have expired. Ask {0} to invite you again.", entry.inviter() ) );
						}
					} );
				}, "endershare-accept-invitation" ).start();
			}
			@Override
			public void downloadWorld( MinecraftDashboard.ServerEntry entry )
			{
				downloadRemoteWorld( entry );
			}
			@Override
			public void toggleServer()
			{
				toggleServerFromDashboard();
			}
			@Override
			public void sendLinkChat( String text )
			{
				if( linkSeeker != null )
					linkSeeker.sendChat( text );
			}

			@Override
			public void refreshNetwork()
			{
				refreshNetworkAsync();
			}
			@Override
			public void syncNow()
			{
				synchronizeNow();
			}
			@Override
			public void importWorld()
			{
				importWorldFromDashboard();
			}
			@Override
			public void openModsFolder()
			{
				openModsFolderFromDashboard();
			}
			@Override
			public String rememberedVersion( Path world )
			{
				String repo = repoFullNameForPath( world.toString() );
				return app.MinecraftLauncher.rememberedJoinVersion( repo == null ? world.toString() : repo );
			}
			@Override
			public void openServerFolder()
			{
				openSelectedServerFolder();
			}
			@Override
			public void saveServerSettings( MinecraftDashboard.SettingsDraft settings )
			{
				saveServerSettingsFromDashboard( settings );
			}
			@Override
			public void editOperators()
			{
				GeneralConfigurationsWindows.generalConfigurations();
			}
			@Override
			public void changeLanguage( UiSettings.Language language )
			{
				MainFrame.this.changeLanguage( language );
			}
			@Override
			public void changeTheme( UiSettings.Theme theme )
			{
				MainFrame.this.changeTheme( theme );
			}
			@Override
			public void createRepository()
			{
				createRepositoryFromDashboard();
			}
			@Override
			public void findCopies()
			{
				findEarlierCopies();
			}
			@Override
			public void goBackTo( jgit.WorldCopies.Copy copy )
			{
				goBackToCopy( copy );
			}
			@Override
			public void reconnectPublicAddress()
			{
				PlayitTunnel tunnel = activePlayitTunnel;
				if( tunnel != null )
					tunnel.reconnect( "lo pide la persona" );
			}
			@Override
			public void copyNow()
			{
				if( serverIsOn )
					GitUtils.copyNow();
				else
					createRepositoryFromDashboard();
			}
			@Override
			public void signIntoGitHub()
			{
				MainFrame.this.signIntoGitHub();
			}
			@Override
			public void signOutOfGitHub()
			{
				TokenStore.clear();
				refreshDashboardState();
			}
			@Override
			public void inviteHost()
			{
				GitWindows.addHostingUser();
			}
			@Override
			public void sendCommand( String command )
			{
				if( serverIsOn && serverProcess != null && serverWriter != null )
				{
					String normalized = command == null ? "" : command.trim();
					if( "stop".equalsIgnoreCase( normalized ) || "/stop".equalsIgnoreCase( normalized ) )
						turnOffServer();
					else
						ForgeUtils.sendCommand( command, serverProcess, serverWriter );
				}
			}
		} );
	}

	// ---- FASE 6 — Descubrimiento de red y refresco del dashboard -------------

	/**
	 * Sondea la red P2P y traduce el resultado a fase del dashboard. Solo se
	 * adopta la lista de jugadores del peer remoto cuando el servidor local esta
	 * parado: con el nuestro encendido, la verdad la tiene la consola de Forge.
	 */
	public void checkServerStatus()
	{
		if( serverOpenedDirectory == null )
		{
			forgetRemoteHost();
			setDashboardPhase( Phase.NO_SERVER, "" );
			return;
		}
		if( startInProgress.get() || stopInProgress.get() )
			return;
		if( serverIsOn )
		{
			forgetRemoteHost();
			setDashboardPhase( Phase.ONLINE, lazy( "Players can come in." ) );
			return;
		}

		NetworkDiscoverClient.DiscoveryResult discovery = NetworkDiscoverClient.surroundDiscoverStatus( networkName, actualServerPort,
				3000 );
		boolean remoteHostFound = discovery.found();
		String name = null;
		String address = remoteHostFound ? withPort( discovery.host() ) : null;
		if( remoteHostFound && discovery.rosterAvailable() )
			playerPresence.replaceSnapshot( discovery.players(), discovery.onlinePlayers(), discovery.maxPlayers() );
		else
			playerPresence.reset( ForgeUtils.getMaxPlayers( serverOpenedDirectory.toPath() ) );

		// El discovery UDP solo ve la LAN: sin host ahi, el escaneo consulta ademas
		// el candado de GitHub, que es el mismo arbitro que usa START. Asi buscar y
		// arrancar cuentan la misma historia cuando el otro hospeda por internet
		if( !remoteHostFound )
		{
			HostLock.Status lock = cachedHostLockStatus();
			if( lock != null && lock.locked() && !lock.mine() && !lock.stale() )
			{
				remoteHostFound = true;
				name = lock.hostNickname();
				jgit.HostLock.HostDetails details = lock.details();
				if( details != null )
				{
					address = details.tunnelAddress();
					if( details.onlinePlayers() >= 0 && details.maxPlayers() > 0 )
						playerPresence.replaceSnapshot( List.of(), details.onlinePlayers(), details.maxPlayers() );
				}
			}
		}
		// La busqueda tarda segundos: si mientras tanto se ha arrancado, manda eso
		if( serverIsOn || startInProgress.get() || stopInProgress.get() )
			return;
		remoteHostName = name;
		remoteHostAddress = address;
		if( remoteHostFound )
			setDashboardPhase( Phase.REMOTE_HOST, name == null ? lazy( "Someone on your network has it open." )
					: lazy( "{0} has it open.", name ) );
		else if( isHostUnknown() )
			setDashboardPhase( Phase.OFFLINE, lazy( "GitHub is not answering, so it is not known if someone has it open." ) );
		else
			setDashboardPhase( Phase.OFFLINE, lazy( "Nobody has it open. You can start it." ) );
	}

	private boolean isHostUnknown()
	{
		HostLock.Status lock = cachedHostLockStatus();
		return lock != null && !lock.known();
	}

	private void forgetRemoteHost()
	{
		remoteHostName = null;
		remoteHostAddress = null;
	}

	/** Minecraft da por hecho el 25565: con ese puerto la direccion se escribe sin el. */
	private static String withPort( String host )
	{
		return actualServerPort == 25565 ? host : host + ":" + actualServerPort;
	}

	/** Lo que hay que pegar en Minecraft para entrar en el mundo que esta abierto ahora, o null. */
	private String joinAddress( PlayitAgentFile playitAgent )
	{
		if( dashboardPhase == Phase.REMOTE_HOST )
			return remoteHostAddress;
		if( !serverIsOn )
			return null;
		if( playitAgent != null && playitAgent.enabled && playitAgent.tunnel_address != null )
			return playitAgent.tunnel_address;
		return ownAddress != null ? ownAddress : localNetworkAddress();
	}

	/** Los rangos de Tailscale (100.64 a 100.127), Hamachi (25) y Radmin (26). */
	private static boolean isVpn( java.net.InetAddress address )
	{
		int first = address.getAddress()[0] & 0xFF;
		int second = address.getAddress()[1] & 0xFF;
		return first == 25 || first == 26 || (first == 100 && second >= 64 && second < 128);
	}

	/** Direccion de esta maquina en su red: la que sirve a quien juega en casa o por VPN. */
	private static String localNetworkAddress()
	{
		String result = null;
		try
		{
			result = java.net.NetworkInterface.networkInterfaces()
					.flatMap( java.net.NetworkInterface::inetAddresses )
					.filter( address -> address instanceof java.net.Inet4Address && (address.isSiteLocalAddress() || isVpn( address )) )
					.sorted( java.util.Comparator.comparing( address -> !isVpn( address ) ) )
					.map( address -> withPort( address.getHostAddress() ) )
					.findFirst().orElse( null );
		}
		catch( java.net.SocketException noInterfaces )
		{
			// Sin red no hay direccion que dar, y la interfaz lo dice
		}
		return result;
	}

	private volatile HostLock.Status lastHostLockStatus;
	private volatile long lastHostLockCheckMillis;

	/**
	 * Estado del candado de GitHub con cache de 60 segundos: el polling de fase
	 * remota repite el escaneo cada 10 y no debe convertirse en una rafaga de
	 * llamadas a la API. Devuelve null cuando no hay repo enlazado o sesion.
	 */
	private HostLock.Status cachedHostLockStatus()
	{
		HostLock.Status result = null;
		do
		{
			if( serverOpenedDirectory == null || !TokenStore.sessionIsOpened() )
				break;
			Path selectedServer = serverOpenedDirectory.toPath();
			if( !GitUtils.repoExistInPath( selectedServer ) || !GitUtils.hasRemoteOrigin( selectedServer ) )
				break;
			long now = System.currentTimeMillis();
			if( lastHostLockStatus != null && now - lastHostLockCheckMillis < 60_000 )
			{
				result = lastHostLockStatus;
				break;
			}
			String repoFullName = GitUtils.remoteRepoFullName( selectedServer );
			if( repoFullName == null || repoFullName.isBlank() )
				break;
			result = HostLock.readStatus( repoFullName );
			// Un «no contesta» no se guarda un minuto: se vuelve a preguntar en la siguiente
			lastHostLockStatus = result.known() ? result : null;
			lastHostLockCheckMillis = now;
		} while( false );
		return result;
	}

	public void openServerOptions( JPanel fatherFrame )
	{
		if( serverOpenedDirectory == null )
			loadMostRecentServer();
		if( serverOpenedDirectory != null && TokenStore.sessionIsOpened() )
		{
			boolean linkedGitRepository = GitUtils.repoExistInPath( serverOpenedDirectory.toPath() )
					&& GitUtils.hasRemoteOrigin( serverOpenedDirectory.toPath() );
			boolean noProviderSelected = cloudProviderInUse == null || cloudProviderInUse.isBlank()
					|| "noCloudProvider".equals( cloudProviderInUse );
			if( linkedGitRepository || noProviderSelected )
				selectGitHubProvider();
		}

		turnOnOffBtn = dashboard == null ? null : dashboard.primaryActionButton();
		if( serverOpenedDirectory == null )
		{
			dashboardPhase = Phase.NO_SERVER;
			dashboardPhaseDetail = "";
			forgetRemoteHost();
		}
		else
		{
			actualServerPort = ForgeUtils.getServerPort( serverOpenedDirectory.toPath() );
			if( dashboardPhase == Phase.NO_SERVER )
			{
				dashboardPhase = serverIsOn ? Phase.ONLINE : Phase.OFFLINE;
				dashboardPhaseDetail = "";
			}
		}

		refreshDashboardState();
		fatherFrame.revalidate();
		fatherFrame.repaint();
		boolean configuringBackup = configurePrivateBackupAsync( false );
		if( serverOpenedDirectory != null && !serverIsOn && !configuringBackup )
			refreshNetworkAsync();
	}

	private void showDashboardPage( MinecraftDashboard.Page page )
	{
		if( dashboard != null )
			dashboard.showPage( page );
	}

	/** {@code detail} es un texto o un {@link app.Texts.Message}, que cambia con el idioma. */
	private void setDashboardPhase( Phase phase, Object detail )
	{
		dashboardPhase = phase;
		dashboardPhaseDetail = detail;
		if( phase != Phase.ERROR )
			dashboardError = "";
		refreshDashboardState();
	}

	private void refreshDashboardState()
	{
		if( dashboard == null )
			return;
		if( !SwingUtilities.isEventDispatchThread() )
		{
			SwingUtilities.invokeLater( this::refreshDashboardState );
			return;
		}

		boolean loaded = serverOpenedDirectory != null;
		boolean authenticated = TokenStore.sessionIsOpened();
		boolean linked = loaded && linkedRepoStatusCached( serverOpenedDirectory.toPath() );
		String account = null;
		if( authenticated )
		{
			try
			{
				account = TokenStore.getSavedUserData().getOrDefault( "nickname", "GitHub" );
			}
			catch( Exception accountReadFailure )
			{
				// Token guardado pero ilegible o corrupto: se degrada a "no autenticado"
				// para que la UI ofrezca volver a entrar en vez de mentir con un nombre
				authenticated = false;
				app.Log.event( "UI", "La sesion de GitHub guardada no pudo leerse", accountReadFailure );
			}
		}

		String serverName = loaded ? getServerName() : null;
		String serverPath = loaded ? serverOpenedDirectory.getAbsolutePath() : null;
		String port = loaded ? Integer.toString( ForgeUtils.getServerPort( serverOpenedDirectory.toPath() ) ) : null;
		String ram = "—";
		if( loaded )
		{
			try
			{
				ram = ForgeUtils.getServerRAMAlloc( serverOpenedDirectory.toPath() ).replace( "-Xmx", "" );
			}
			catch( Exception ramReadFailure )
			{
				// Este refresco corre cada pocos segundos: si user_jvm_args.txt falta o no
				// se deja leer se muestra "—" y se sigue, sin llenar el log de ruido
				ram = "—";
			}
		}
		// El repositorio real y no «cuenta/carpeta»: un mundo compartido es de otra
		// persona, y la carpeta de este ordenador puede llamarse de otra manera
		String repository = linked ? repoFullNameForPath( serverPath ) : null;
		String displayedSyncState;
		if( !isGitHubSelected() )
			displayedSyncState = authenticated ? "STANDBY" : "DISABLED";
		else if( !authenticated )
			displayedSyncState = "AUTH REQUIRED";
		else if( !linked )
			displayedSyncState = "NOT LINKED";
		else
			displayedSyncState = "NOT CONFIGURED".equals( syncState ) ? "READY" : syncState;
		PlayerPresenceTracker.Snapshot presence = playerPresence.snapshot();

		PlayitAgentFile playitAgent = loaded ? PlayitAgentFile.load( serverOpenedDirectory.toPath() ) : null;

		MinecraftDashboard.State dashboardState = new MinecraftDashboard.State(
				loaded,
				loaded ? dashboardPhase : Phase.NO_SERVER,
				loaded ? dashboardPhaseDetail.toString() : "",
				serverName,
				serverPath,
				remoteHostName,
				joinAddress( playitAgent ),
				port,
				ram,
				networkName,
				loaded ? LoaderKind.detect( serverOpenedDirectory.toPath() ).displayName() : null,
				presence.players(),
				presence.onlineCount(),
				presence.maxPlayers(),
				authenticated,
				linked,
				account,
				repository,
				displayedSyncState,
				linked ? lastConfirmedCopy : null,
				dashboardError.toString(),
				decoratedRecentServers() );
		dashboard.setState( dashboardState );
		dashboard.showLocalAddress( serverIsOn ? localNetworkAddress() : null );
		refreshPeople( authenticated ? repository : null );
		dashboard.showPublicUrl( playitAgent != null && playitAgent.enabled, playitAgent == null ? null : playitAgent.tunnel_address );
		turnOnOffBtn = dashboard.primaryActionButton();
		consoleArea = dashboard.consoleArea();
	}

	// Quien puede abrir el mundo: cambia muy de tarde en tarde, asi que se pregunta
	// a GitHub al entrar en el y luego cada diez minutos
	private static final long PEOPLE_REFRESH_MILLIS = 10 * 60 * 1000L;
	private String peopleRepository                 = null;
	private long peopleAskedMillis                  = 0;

	private void refreshPeople( String repository )
	{
		boolean sameWorld = java.util.Objects.equals( repository, peopleRepository );
		if( sameWorld && System.currentTimeMillis() - peopleAskedMillis < PEOPLE_REFRESH_MILLIS )
			return;
		peopleRepository  = repository;
		peopleAskedMillis = System.currentTimeMillis();
		if( !sameWorld )
			dashboard.showPeople( List.of() );
		if( repository == null )
			return;
		new Thread( () ->
		{
			List<String> people = GitUtils.peopleOf( repository );
			SwingUtilities.invokeLater( () ->
			{
				// Una respuesta del mundo anterior no puede quedarse en este
				if( repository.equals( peopleRepository ) && !people.isEmpty() )
					dashboard.showPeople( people );
			} );
		}, "endershare-people" ).start();
	}

	// ---- FASE 7 — Actualizador -----------------------------------------------

	private volatile String lastOfferedUpdateVersion = null;
	/** Sin sesion GitHub da 60 consultas por hora a TODA la casa: una por minuto las gastaba enteras. */
	private static final int ANONYMOUS_UPDATE_CHECK_MINUTES = 10;
	private int minutesSinceUpdateCheck = 0;

	/**
	 * Comprobacion de version contra las releases publicas de GitHub: una al
	 * arrancar y despues cada minuto mientras la app siga abierta. Una sesion de
	 * hosting dura horas y con un unico chequeo al inicio no se enteraria nunca.
	 * Cada version se ofrece exactamente una vez; el resto del tiempo, silencio.
	 */
	private void checkForUpdatesAsync()
	{
		runUpdateCheck();
		javax.swing.Timer periodicUpdateCheck = new javax.swing.Timer( 60 * 1000, event ->
		{
			minutesSinceUpdateCheck++;
			if( TokenStore.sessionIsOpened() || minutesSinceUpdateCheck >= ANONYMOUS_UPDATE_CHECK_MINUTES )
				runUpdateCheck();
		} );
		periodicUpdateCheck.setRepeats( true );
		periodicUpdateCheck.start();
	}

	private void runUpdateCheck()
	{
		minutesSinceUpdateCheck = 0;
		Thread checker = new Thread( () -> app.UpdateChecker.findNewerRelease().ifPresent( release -> SwingUtilities.invokeLater( () ->
		{
			if( release.version().equals( lastOfferedUpdateVersion ) )
				return;
			lastOfferedUpdateVersion = release.version();
			// Actualizar cierra la aplicacion: si hay un mundo abierto se dice que se
			// para con el ciclo completo (copia confirmada y mundo libre)
			String message = tr( "You have {0}. It downloads, closes Endershare and opens the new version.", app.UpdateChecker.currentVersion() );
			if( serverIsOn )
				message += "\n\n" + tr( "Your world is running: it is stopped and copied to GitHub first. Nothing is lost." );
			if( !Dialogs.confirm( tr( "Endershare {0} is available", release.version() ), message, tr( "Update now" ) ) )
			{
				if( serverIsOn )
				{
					app.Log.event( "UPDATER", "Actualizacion a " + release.version() + " aplazada por estar hosteando" );
				}
				return;
			}
			startSelfUpdate( release );
		} ) ), "endershare-update-check" );
		checker.setDaemon( true );
		checker.start();
	}

	/**
	 * Descarga el instalador en segundo plano y, cuando esta completo en disco,
	 * cierra la app por el ciclo seguro dejandolo lanzado. Si la descarga falla,
	 * se degrada al comportamiento antiguo: abrir la descarga en el navegador
	 * sin cerrar nada.
	 */
	private void startSelfUpdate( app.UpdateChecker.ReleaseInfo release )
	{
		appendDashboardActivity( tr( "Downloading Endershare {0}", release.version() ) );
		Thread downloader = new Thread( () ->
		{
			java.nio.file.Path installer = null;
			try
			{
				installer = app.SelfUpdater.downloadInstaller( release.downloadUrl(),
						app.SelfUpdater.installerFileName( release.downloadUrl(), release.version() ) );
			}
			catch( Exception downloadFailure )
			{
				app.Log.event( "UPDATER", "La descarga del instalador fallo; se degrada al navegador", downloadFailure );
			}
			if( installer == null )
			{
				ForgeUtils.openURL( release.downloadUrl() != null ? release.downloadUrl() : release.pageUrl() );
				return;
			}
			pendingInstallerToLaunch = installer;
			SwingUtilities.invokeLater( () ->
			{
				appendDashboardActivity( tr( "Endershare {0} downloaded. Closing to install it", release.version() ) );
				saveAndClose();
			} );
		}, "endershare-update-download" );
		downloader.setDaemon( true );
		downloader.start();
	}

	// ---- FASE 8 — Caches y biblioteca de servidores recientes ----------------

	private volatile String linkedRepoCacheKey = null;
	private volatile boolean linkedRepoCacheValue = false;
	private volatile long linkedRepoCacheAtMillis = 0;
	/** Hora de lo ultimo que GitHub ha confirmado de este mundo. */
	private volatile Instant lastConfirmedCopy = null;

	/**
	 * El refresco del dashboard corre cada pocos segundos y cada apertura de JGit
	 * recorre el repo del mundo entero (miles de ficheros, y peor con el antivirus
	 * de Windows). Que el repo este enlazado no cambia casi nunca, asi que se
	 * cachea 30 segundos.
	 */
	private boolean linkedRepoStatusCached( Path serverDirectory )
	{
		String key = serverDirectory.toString();
		long now = System.currentTimeMillis();
		if( key.equals( linkedRepoCacheKey ) && now - linkedRepoCacheAtMillis < 30_000 )
			return linkedRepoCacheValue;
		boolean linked = GitUtils.repoExistInPath( serverDirectory ) && GitUtils.hasRemoteOrigin( serverDirectory );
		linkedRepoCacheKey = key;
		linkedRepoCacheValue = linked;
		lastConfirmedCopy = linked ? GitUtils.lastConfirmedCopy( serverDirectory ) : null;
		linkedRepoCacheAtMillis = now;
		return linked;
	}

	/** Tras vincular, copiar o traer un mundo: lo que se sabia de su repositorio ya no vale. */
	private void forgetRepositoryCaches()
	{
		linkedRepoCacheAtMillis = 0;
		repoNameByPath.clear();
	}

	private volatile List<MinecraftDashboard.ServerEntry> recentServersCache = null;
	private volatile String recentServersCacheKey = null;

	private List<MinecraftDashboard.ServerEntry> readRecentServers()
	{
		// El refresco del dashboard llama esto cada pocos segundos: relee el fichero y
		// re-detecta el loader de cada server solo cuando el fichero o la seleccion cambian
		Path recentServersPath = app.AppPaths.dataFile( "recentServers.properties" );
		long fileStamp = 0;
		try
		{
			if( Files.exists( recentServersPath ) )
				fileStamp = Files.getLastModifiedTime( recentServersPath ).toMillis();
		}
		catch( IOException stampFailure )
		{
			// Sin marca de tiempo el cacheKey queda en 0 y se recalcula la lista: mas
			// trabajo, pero nunca datos rancios
		}
		String selectedPath = serverOpenedDirectory == null ? "" : serverOpenedDirectory.getAbsolutePath();
		String cacheKey = fileStamp + "|" + selectedPath;
		List<MinecraftDashboard.ServerEntry> cached = recentServersCache;
		if( cached != null && cacheKey.equals( recentServersCacheKey ) )
			return cached;

		List<MinecraftDashboard.ServerEntry> entries = new ArrayList<>();
		List<String> paths = new ArrayList<>();
		Properties properties = new Properties();
		if( Files.exists( recentServersPath ) )
		{
			try (FileInputStream input = new FileInputStream( recentServersPath.toFile() ))
			{
				properties.load( input );
				String value = properties.getProperty( "recentServers", "" );
				for( String path : value.split( "\\|" ) )
				{
					if( !path.isBlank() && !paths.contains( path ) )
						paths.add( path );
				}
			}
			catch( IOException readFailure )
			{
				// Fichero ilegible: se degrada a lista vacia y el usuario siempre puede
				// volver a abrir la carpeta a mano
				app.Log.event( "UI", "La lista de servidores recientes no pudo leerse", readFailure );
			}
		}
		if( serverOpenedDirectory != null )
		{
			// El servidor abierto encabeza siempre la lista, este o no en el fichero
			String current = serverOpenedDirectory.getAbsolutePath().replace( '\\', '/' );
			paths.remove( current );
			paths.add( 0, current );
		}
		for( String path : paths )
		{
			File directory = new File( path );
			String name = directory.getName().isBlank() ? path : directory.getName();
			boolean selected = serverOpenedDirectory != null
					&& directory.getAbsolutePath().equals( serverOpenedDirectory.getAbsolutePath() );
			Kind kind = ForgeUtils.hasServerStartupCommand( directory.toPath() ) ? Kind.LOCAL : Kind.BROKEN;
			String loader = LoaderKind.detect( directory.toPath() ).displayName();
			entries.add( new MinecraftDashboard.ServerEntry( name, path, loader, kind, selected, null, null, null ) );
		}
		recentServersCache = entries;
		recentServersCacheKey = cacheKey;
		return entries;
	}

	// Path del server -> repo de GitHub; leer el remote toca disco, asi que se
	// resuelve una sola vez por ruta ("" = sin repo enlazado)
	private final java.util.concurrent.ConcurrentHashMap<String, String> repoNameByPath = new java.util.concurrent.ConcurrentHashMap<>();

	private String repoFullNameForPath( String path )
	{
		String repo = repoNameByPath.computeIfAbsent( path, key ->
		{
			try
			{
				Path directory = Path.of( key );
				String resolved = GitUtils.repoExistInPath( directory ) && GitUtils.hasRemoteOrigin( directory )
						? GitUtils.remoteRepoFullName( directory )
						: null;
				return resolved == null ? "" : resolved;
			}
			catch( Exception unreadableRepo )
			{
				return "";
			}
		} );
		return repo.isEmpty() ? null : repo;
	}

	/**
	 * Filas de la pagina SERVERS: los servers locales recientes decorados con el
	 * estado en vivo del escaner, mas los mundos suscritos que no estan clonados
	 * en esta maquina. La base cacheada no incluye el estado: se decora en cada
	 * refresco (baratisimo, es un lookup en memoria) para que las tarjetas
	 * cambien en cuanto el escaner ve algo nuevo.
	 */
	private List<MinecraftDashboard.ServerEntry> decoratedRecentServers()
	{
		List<MinecraftDashboard.ServerEntry> base = readRecentServers();
		if( worldStatusScanner == null )
			return base;
		List<MinecraftDashboard.ServerEntry> decorated = new ArrayList<>();
		java.util.Set<String> coveredRepos = new java.util.HashSet<>();
		for( MinecraftDashboard.ServerEntry entry : base )
		{
			String repo = repoFullNameForPath( entry.path() );
			MinecraftDashboard.ServerEntry enriched = entry;
			// El mundo que corre en esta maquina esta abierto lo sepa GitHub o no: sin
			// sesion, el escaner no contesta y la lista lo daba por libre
			if( entry.selected() && serverIsOn )
			{
				if( repo != null )
					coveredRepos.add( repo );
				enriched = new MinecraftDashboard.ServerEntry( entry.name(), entry.path(), entry.loader(), entry.kind(),
						true, hostedHere( Path.of( entry.path() ) ), null, null );
			}
			else if( repo != null )
			{
				coveredRepos.add( repo );
				var status = worldStatusScanner.statusOf( repo ).orElse( null );
				if( status != null )
				{
					enriched = new MinecraftDashboard.ServerEntry( entry.name(), entry.path(), entry.loader(), entry.kind(),
							entry.selected(), worldOf( status ), null, null );
				}
			}
			decorated.add( enriched );
		}
		// Mundos suscritos o descubiertos en GitHub sin copia local: se ven (y se
		// puede copiar su IP si estan vivos) aunque nunca se hayan clonado aqui
		java.util.Set<String> hidden                       = app.HiddenWorlds.all();
		java.util.LinkedHashMap<String, Kind> remoteWorlds = new java.util.LinkedHashMap<>();
		for( String repo : app.WorldSubscriptions.all( quietNickname() ) )
			remoteWorlds.put( repo, Kind.SHARED_REMOTE );
		for( jgit.WorldDiscovery.World world : discoveredWorlds() )
		{
			remoteWorlds.put( world.repoFullName(),
					world.access() == jgit.WorldDiscovery.Access.OWNER ? Kind.OWN_REMOTE : Kind.SHARED_REMOTE );
		}
		for( java.util.Map.Entry<String, Kind> remote : remoteWorlds.entrySet() )
		{
			String repo = remote.getKey();
			if( coveredRepos.contains( repo ) || hidden.contains( repo ) )
				continue;
			coveredRepos.add( repo );
			var status = worldStatusScanner.statusOf( repo ).orElse( null );
			decorated.add( new MinecraftDashboard.ServerEntry( worldNameOf( repo ), repo, null, remote.getValue(), false,
					status == null ? null : worldOf( status ), null, null ) );
		}
		// Invitaciones pendientes: tarjeta con ACCEPT; al aceptar pasa a ser un mundo mas
		for( jgit.WorldDiscovery.Invitation invitation : pendingInvitations() )
		{
			if( coveredRepos.contains( invitation.repoFullName() ) )
				continue;
			decorated.add( new MinecraftDashboard.ServerEntry( worldNameOf( invitation.repoFullName() ), invitation.repoFullName(),
					null, Kind.INVITATION, false, null, invitation.inviter(), invitation.id() ) );
		}
		return decorated;
	}

	/** El mundo abierto en esta maquina, con lo que ya se sabe sin preguntar a GitHub. */
	private MinecraftDashboard.World hostedHere( Path server )
	{
		PlayerPresenceTracker.Snapshot presence = playerPresence.snapshot();
		PlayitAgentFile agent                   = PlayitAgentFile.load( server );
		String address                          = agent != null && agent.enabled ? agent.tunnel_address : null;
		return new MinecraftDashboard.World( true, true, quietNickname(), presence.onlineCount(), presence.maxPlayers(),
				ForgeUtils.getMinecraftVersion( server ), address );
	}

	private static String worldNameOf( String repoFullName )
	{
		return repoFullName.contains( "/" ) ? repoFullName.substring( repoFullName.indexOf( '/' ) + 1 ) : repoFullName;
	}

	private static MinecraftDashboard.World worldOf( app.WorldStatusScanner.WorldStatus status )
	{
		if( !status.known() )
			return MinecraftDashboard.World.unknown();
		if( !status.hosted() )
			return MinecraftDashboard.World.free();
		jgit.HostLock.HostDetails details = status.details() == null ? jgit.HostLock.HostDetails.empty() : status.details();
		return new MinecraftDashboard.World( true, status.mine(), status.hostNickname(), details.onlinePlayers(), details.maxPlayers(),
				details.minecraftVersion(), details.tunnelAddress() );
	}

	/**
	 * JOIN/PLAY de una tarjeta, flujo completo sin mods: el server queda en la
	 * lista Multiplayer (servers.dat), se elige version mirando lo que el
	 * jugador ya tiene instalado, y con Quick Play (1.20+) el juego arranca YA
	 * DENTRO del server. Si Minecraft esta abierto, se ofrece cerrarlo y entrar
	 * directo — un cliente en marcha no se puede teledirigir sin mod. De la
	 * cuenta se encarga el launcher: aqui no se toca ninguna credencial.
	 */
	private void launchGameForWorld( MinecraftDashboard.ServerEntry entry )
	{
		new Thread( () ->
		{
			String repo = entry.remoteOnly() ? entry.path() : repoFullNameForPath( entry.path() );
			var status = repo == null || worldStatusScanner == null
					? null
					: worldStatusScanner.statusOf( repo ).orElse( null );
			jgit.HostLock.HostDetails details = status == null ? null : status.details();
			String address = details == null ? null : details.tunnelAddress();
			String version = details == null ? null : details.minecraftVersion();
			// Con copia local, la carpeta del server es mejor fuente de version que
			// un lease que quiza la omitio
			if( version == null && !entry.remoteOnly() )
				version = ForgeUtils.getMinecraftVersion( Path.of( entry.path() ) );
			// En el ordenador que lo tiene abierto se entra directo: por la direccion
			// publica cada paso del jugador saldria a internet para volver aqui
			boolean hostedHere = serverIsOn && entry.selected() && !entry.remoteOnly();
			if( hostedHere )
				address = actualServerPort == 25565 ? "localhost" : "localhost:" + actualServerPort;
			else if( address != null )
				copyAddressToClipboard( address );

			// 1. Version de juego: la que ya eligio para este mundo; si no, la del perfil
			// suyo que uso mas tarde y sirve (con sus mods y sus shaders); y solo si no
			// tiene ninguno y hay varias instaladas, se le pregunta una vez
			Path minecraftDirectory = app.MinecraftLauncher.defaultMinecraftDirectory();
			String worldKey         = repo == null ? entry.path() : repo;
			String baseVersion      = version;
			java.util.List<String> candidates = version == null ? java.util.List.of()
					: app.MinecraftLauncher.installedVersionCandidates( minecraftDirectory, version );
			var profiles          = app.MinecraftLauncher.defaultProfilesFile();
			String remembered     = app.MinecraftLauncher.rememberedJoinVersion( worldKey );
			var ownProfile        = app.MinecraftLauncher.lastUsedProfile( profiles,
					remembered != null && candidates.contains( remembered ) ? java.util.List.of( remembered ) : candidates );
			if( remembered != null && candidates.contains( remembered ) )
			{
				baseVersion = remembered;
			}
			else if( ownProfile != null )
			{
				baseVersion = ownProfile.versionId();
			}
			else if( candidates.size() > 1 )
			{
				String chosen = Dialogs.select( tr( "Which Minecraft do you want to use?" ),
						tr( "{0} uses {1}. These versions you have can go in.", entry.name(), version ), tr( "Play" ), candidates );
				if( chosen == null )
				{
					appendDashboardActivity( tr( "You did not go in" ) );
					return;
				}
				baseVersion = chosen;
				app.MinecraftLauncher.rememberJoinVersion( worldKey, chosen );
			}
			Path gameDirectory = ownProfile == null ? null : ownProfile.gameDirectory();

			// Quien deje el juego abierto entra desde su lista de Multijugador: el mundo
			// tiene que estar ya en ella
			String listedName = "Endershare · " + entry.name();
			if( address != null )
				app.ServersDat.upsertServer( (gameDirectory == null ? minecraftDirectory : gameDirectory).resolve( "servers.dat" ), listedName, address );

			// 2. Con el juego YA abierto no se puede entrar solo: se ofrece cerrar.
			// El proceso del server hosteado por esta app queda excluido SIEMPRE
			var runningClient = app.RunningMinecraftClient.find( hostedServerPids() );
			if( runningClient.isPresent() )
			{
				String runningVersion = runningClient.get().versionId();
				boolean sameVersion = version != null && runningVersion != null && app.MinecraftLauncher.namesVersion( runningVersion, version );
				String message = sameVersion
						? tr( "{0} is already in your Minecraft server list. To go straight in, Minecraft has to close and open again.", entry.name() )
						: tr( "You have {0} open and {1} uses {2}. Minecraft has to close and open again with the right version.",
								runningVersion == null ? tr( "another version" ) : runningVersion, entry.name(),
								version == null ? tr( "another version" ) : version );
				boolean close = Dialogs.choose( tr( "Minecraft is already open" ), message, null, ButtonKind.PRIMARY,
						tr( "Close it and go in" ), tr( "Leave it open" ) ) == 0;
				if( !close )
				{
					appendDashboardActivity( tr( "Minecraft stays open. The world is in your server list" ) );
					return;
				}
				if( !app.RunningMinecraftClient.close( runningClient.get().pid() ) )
				{
					appendDashboardActivity( tr( "Minecraft could not be closed. Go in from its server list" ) );
					return;
				}
				appendDashboardActivity( tr( "Minecraft closed to open it with the right version" ) );
			}

			if( version == null )
			{
				// Sin version conocida no hay perfil fiable ni quick play: launcher
				// abierto y direccion copiada, como el flujo clasico
				boolean opened = app.MinecraftLauncher.openLauncher();
				appendDashboardActivity( opened
						? tr( "Launcher open. Choose the version by hand: the address is copied" )
						: tr( "The Minecraft launcher is not on this computer" ) );
				return;
			}

			// 3. Mods del mundo: un server Forge/NeoForge exige que el cliente lleve
			// exactamente sus mods, asi que con copia local el perfil usa una carpeta
			// de juego propia con los mods del server sincronizados. Fabric se queda
			// como estaba: sus servers suelen llevar mods solo de servidor y el
			// jugador tiene los suyos de cliente en la carpeta por defecto
			if( !entry.remoteOnly() && app.MinecraftLauncher.isModdedVersion( baseVersion, version )
					&& LoaderKind.detect( Path.of( entry.path() ) ) != LoaderKind.FABRIC
					&& app.ClientMods.worldHasMods( Path.of( entry.path() ) ) )
			{
				gameDirectory = app.MinecraftLauncher.worldGameDirectory( minecraftDirectory, entry.name() );
				try
				{
					app.ClientMods.Sync synced = app.ClientMods.sync( Path.of( entry.path() ), gameDirectory );
					appendDashboardActivity( tr( "Mods of {0} ready: {1} in total, {2} new, {3} removed", entry.name(), synced.total(),
							synced.copied(), synced.removed() ) );
				}
				catch( IOException syncFailure )
				{
					app.Log.event( "MC_LAUNCHER", "No se pudieron sincronizar los mods del cliente", syncFailure );
					appendDashboardActivity( tr( "The mods could not be copied. Going in with the ones already there" ) );
				}
			}

			// 4. Otra vez en la lista, ahora con el juego cerrado (al salir escribe la suya
			// encima) y en la carpeta definitiva, que con mods de Forge es la del mundo
			boolean listed = address != null && app.ServersDat.upsertServer(
					(gameDirectory == null ? minecraftDirectory : gameDirectory).resolve( "servers.dat" ), listedName, address );
			if( listed )
				appendDashboardActivity( tr( "{0} is now in your Minecraft server list", entry.name() ) );

			// 5. Quick play (1.20+): version heredada con --quickPlayMultiplayer para que
			// el juego arranque dentro del server; en las anteriores no existe y el
			// jugador entra desde su lista
			app.MinecraftLauncher.closeRunningLauncher();
			boolean quickPlay = address != null && app.MinecraftLauncher.supportsQuickPlay( version )
					&& app.MinecraftLauncher.writeQuickPlayVersion( minecraftDirectory, baseVersion, address );
			String profileVersion = quickPlay ? app.MinecraftLauncher.QUICK_PLAY_VERSION_ID : baseVersion;
			boolean profileReady = app.MinecraftLauncher.upsertProfile( profiles, entry.name(), profileVersion, gameDirectory,
					ownProfile == null ? null : ownProfile.javaArgs() );
			boolean launcherOpened = app.MinecraftLauncher.openLauncher();

			String summary;
			if( launcherOpened )
			{
				if( quickPlay )
					summary = tr( "Launcher open. Press play and you appear inside {0}", entry.name() );
				else if( listed && profileReady )
					summary = tr( "Launcher open. Press play and go in from Multiplayer, Endershare · {0}", entry.name() );
				else if( profileReady )
					summary = tr( "Launcher open with Minecraft {0}", baseVersion );
				else
					summary = tr( "Launcher open" );
			}
			else
			{
				summary = address != null
						? tr( "The Minecraft launcher is not on this computer. The address is copied" )
						: tr( "The Minecraft launcher is not on this computer" );
			}
			appendDashboardActivity( summary );
		}, "endershare-play-world" ).start();
	}

	// El mundo que se esta arrancando para jugar, y desde cuando: si el arranque no
	// llega a nada, un «Jugar» de hace rato no puede abrir Minecraft mas tarde
	private volatile String playWhenReadyPath = null;
	private volatile long playWhenReadyMillis = 0;
	private static final long PLAY_WHEN_READY_MILLIS = 5 * 60 * 1000L;

	/** Jugar: si el mundo es de este ordenador y nadie lo tiene abierto, lo arranca antes. */
	private void playWorldInOneGo( MinecraftDashboard.ServerEntry entry )
	{
		boolean open = entry.world() != null && entry.world().live();
		if( entry.remoteOnly() || open )
		{
			launchGameForWorld( entry );
			return;
		}
		if( !entry.selected() )
			openKnownServer( entry.path() );
		boolean loaded = serverOpenedDirectory != null
				&& new File( entry.path() ).getAbsolutePath().equals( serverOpenedDirectory.getAbsolutePath() );
		// Con otro mundo en marcha no se cambia: openKnownServer ya ha dicho por que
		if( !loaded || serverIsOn )
			return;
		playWhenReadyMillis = System.currentTimeMillis();
		playWhenReadyPath   = entry.path();
		showDashboardPage( MinecraftDashboard.Page.OVERVIEW );
		startServerFromDashboard();
	}

	/** El mundo ya admite jugadores: si se arranco para jugar, se abre Minecraft. */
	private void playIfItWasAskedFor()
	{
		String path       = playWhenReadyPath;
		playWhenReadyPath = null;
		if( path == null || System.currentTimeMillis() - playWhenReadyMillis > PLAY_WHEN_READY_MILLIS )
			return;
		decoratedRecentServers().stream().filter( entry -> entry.selected() && entry.path().equals( path ) ).findFirst()
				.ifPresent( this::launchGameForWorld );
	}

	/** PIDs que el detector de cliente debe ignorar: esta app y su server hosteado. */
	private static java.util.List<Long> hostedServerPids()
	{
		java.util.List<Long> excluded = new java.util.ArrayList<>();
		excluded.add( ProcessHandle.current().pid() );
		Process hosted = serverProcess;
		if( hosted != null && hosted.isAlive() )
		{
			excluded.add( hosted.pid() );
			hosted.toHandle().descendants().forEach( child -> excluded.add( child.pid() ) );
		}
		return excluded;
	}

	private static void copyAddressToClipboard( String address )
	{
		try
		{
			java.awt.Toolkit.getDefaultToolkit().getSystemClipboard()
					.setContents( new java.awt.datatransfer.StringSelection( address ), null );
		}
		catch( Exception clipboardFailure )
		{
			// Sin portapapeles no se corta el flujo: la direccion tambien esta en pantalla
		}
	}

	private void loadMostRecentServer()
	{
		List<MinecraftDashboard.ServerEntry> entries = readRecentServers();
		if( entries.isEmpty() )
			return;
		File candidate = new File( entries.get( 0 ).path() );
		if( candidate.isDirectory() && ForgeUtils.hasServerStartupCommand( candidate.toPath() ) )
		{
			serverOpenedDirectory = candidate;
			actualServerPort = ForgeUtils.getServerPort( candidate.toPath() );
			playerPresence.reset( ForgeUtils.getMaxPlayers( candidate.toPath() ) );
			dashboardPhase = Phase.OFFLINE;
			dashboardPhaseDetail = "";
		}
	}

	private void openKnownServer( String path )
	{
		File candidate = new File( path );
		if( !candidate.isDirectory() || !ForgeUtils.hasServerStartupCommand( candidate.toPath() ) )
		{
			showError( tr( "There is no server in that folder" ), tr( "Choose the folder of a Forge, NeoForge or Fabric server." ) );
			return;
		}
		if( serverOpenedDirectory != null
				&& !candidate.getAbsoluteFile().equals( serverOpenedDirectory.getAbsoluteFile() )
				&& (serverIsOn || startInProgress.get() || stopInProgress.get() || dashboardPhase.isBusy()) )
		{
			showError( tr( "Another world is in use" ), tr( "Stop it, or wait for it to finish, before opening a different one." ) );
			return;
		}
		if( serverOpenedDirectory == null || !candidate.getAbsoluteFile().equals( serverOpenedDirectory.getAbsoluteFile() ) )
			WorldHealth.current().otherWorld();
		serverOpenedDirectory = candidate;
		lastAutomaticBackupAttempt = null;
		actualServerPort = ForgeUtils.getServerPort( candidate.toPath() );
		playerPresence.reset( ForgeUtils.getMaxPlayers( candidate.toPath() ) );
		dashboardPhase = Phase.OFFLINE;
		dashboardPhaseDetail = "";
		forgetRemoteHost();
		syncState = "NOT CONFIGURED";
		dashboardError = "";
		rememberRecentServer( candidate );
		openServerOptions( contentPane );
		showDashboardPage( MinecraftDashboard.Page.OVERVIEW );
		appendDashboardActivity( tr( "{0} opened", candidate.getName() ) );
	}

	private void rememberRecentServer( File serverDirectory )
	{
		Path recentServersPath = app.AppPaths.dataFile( "recentServers.properties" );
		Properties properties = new Properties();
		try
		{
			Files.createDirectories( recentServersPath.getParent() );
			if( Files.exists( recentServersPath ) )
			{
				try (FileInputStream input = new FileInputStream( recentServersPath.toFile() ))
				{
					properties.load( input );
				}
			}
			String normalized = serverDirectory.getAbsolutePath().replace( '\\', '/' );
			List<String> paths = new ArrayList<>();
			paths.add( normalized );
			for( String existing : properties.getProperty( "recentServers", "" ).split( "\\|" ) )
			{
				if( !existing.isBlank() && !existing.equals( normalized ) && paths.size() < 12 )
					paths.add( existing );
			}
			properties.setProperty( "recentServers", String.join( "|", paths ) );
			try (FileOutputStream output = new FileOutputStream( recentServersPath.toFile() ))
			{
				properties.store( output, "Updated recent servers" );
			}
		}
		catch( IOException writeFailure )
		{
			app.Log.event( "UI", "La lista de servidores recientes no pudo guardarse", writeFailure );
			showError( tr( "The list of worlds could not be saved" ), tr( "Check the permissions of {0}", app.AppPaths.data() ) );
		}
	}

	// ---- FASE 9 — Ciclo de vida del servidor: arranque, sync e importacion ---

	private void toggleServerFromDashboard()
	{
		if( serverOpenedDirectory == null )
		{
			showDashboardPage( MinecraftDashboard.Page.SERVERS );
			return;
		}
		if( serverIsOn )
			turnOffServer();
		else
			startServerFromDashboard();
	}

	private void startServerFromDashboard()
	{
		if( serverIsOn || stopInProgress.get() || !startInProgress.compareAndSet( false, true ) )
			return;
		setDashboardPhase( Phase.DISCOVERING, lazy( "Checking that nobody else has it open." ) );
		new Thread( () ->
		{
			try
			{
				startServer();
			}
			finally
			{
				// Encolado detras de lo que deja el server en marcha: entre medias nadie
				// ve un mundo «ni arrancando ni arrancado»
				SwingUtilities.invokeLater( () -> startInProgress.set( false ) );
			}
		}, "endershare-dashboard-start" ).start();
	}

	/** El arranque entero, fuera del hilo de la interfaz. */
	private void startServer()
	{
		String networkDiscoveryResult = NetworkDiscoverClient.surroundDiscoverIOException( networkName, actualServerPort, 3000 );
		if( !"NotFound".equals( networkDiscoveryResult ) )
		{
			remoteHostName = null;
			remoteHostAddress = withPort( networkDiscoveryResult );
			setDashboardPhase( Phase.REMOTE_HOST, lazy( "Someone on your network has it open." ) );
			Dialogs.info( tr( "Someone already has it open" ), tr( "You can go in at {0}.", withPort( networkDiscoveryResult ) ) );
			return;
		}

		try
		{
			activeHostLockRepo = null;
			ownAddress = null;
			if( isGitHubSelected() )
			{
				if( !TokenStore.sessionIsOpened() )
				{
					syncState = "AUTH REQUIRED";
					setDashboardFailure( lazy( "Sign in to GitHub before starting: this world has its copy there." ) );
					return;
				}
				// SINCRONIZAR ANTES DE SUBIR. Hasta aqui se empujaba primero y se
				// bajaba despues: una copia desfasada commiteaba su disco antes de
				// enterarse de que iba por detras, y ese commit convertia un desfase
				// inocuo en una divergencia irreversible (el mundo es binario y no
				// hay fusion posible). Clasificar primero cuesta un fetch y evita la
				// clase entera de problemas
				if( GitUtils.hasRemoteOrigin( serverOpenedDirectory.toPath() )
						&& !alignWithRemoteBeforeStart( serverOpenedDirectory.toPath() ) )
				{
					return;
				}
				// El lock de GitHub arbitra el hosting por internet; el discovery UDP de
				// arriba solo ve peers dentro de la misma LAN virtual
				if( GitUtils.hasRemoteOrigin( serverOpenedDirectory.toPath() )
						&& !acquireHostLockForStart( GitUtils.remoteRepoFullName( serverOpenedDirectory.toPath() ) ) )
				{
					return;
				}
				// Otra vez, ya con el mundo a nuestro nombre: entre la primera y ahora otro
				// ha podido subir su ultima partida y soltarlo, y se jugaria sobre la vieja
				if( activeHostLockRepo != null && !alignWithRemoteBeforeStart( serverOpenedDirectory.toPath() ) )
				{
					releaseAbandonedStart();
					return;
				}
				setDashboardPhase( Phase.SYNCING, lazy( "Checking the copy on GitHub." ) );
				syncState = GitUtils.hasRemoteOrigin( serverOpenedDirectory.toPath() ) ? "PUSHING" : "INITIALIZING";
				// Con autoridad de host: el alineamiento de arriba ya paso y el lock
				// de GitHub es nuestro, asi que esta maquina manda sobre el mundo
				GitUtils.PrivateBackupSetupResult setup = GitUtils.configurePrivateBackup( serverOpenedDirectory.toPath(),
						getServerName(), true );
				if( !setup.success() )
				{
					// No se suelta: lo de aqui no ha llegado a GitHub, y otro lo abriria sobre el viejo
					syncState = "FAILED";
					setDashboardFailure( lazy( "The copy on GitHub failed: {0}", setup.message() ) );
					return;
				}
				syncState = "UP TO DATE";
				forgetRepositoryCaches();
				appendDashboardActivity( setup.message() );
				// Todo mundo que este usuario hostea queda suscrito: el escaner lo
				// vigilara aunque manana lo hostee otro peer
				app.WorldSubscriptions.subscribe( quietNickname(),
						GitUtils.remoteRepoFullName( serverOpenedDirectory.toPath() ) );
				// Server recién vinculado: el repo no existía al comprobar el lock arriba
				if( activeHostLockRepo == null
						&& !acquireHostLockForStart( GitUtils.remoteRepoFullName( serverOpenedDirectory.toPath() ) ) )
				{
					return;
				}
			}
			if( isGitHubSelected() && GitUtils.repoExistInPath( serverOpenedDirectory.toPath() ) )
			{
				setDashboardPhase( Phase.SYNCING, lazy( "Downloading the latest copy." ) );
				syncState = "PULLING";
				refreshDashboardState();
				// El backup de arriba acaba de dejar el arbol limpio: el pull se salta
				// su status (recorrido completo del mundo) para no pagar dos veces
				if( !TokenStore.sessionIsOpened() || !GitUtils.hasRemoteOrigin( serverOpenedDirectory.toPath() )
						|| !GitUtils.pull( serverOpenedDirectory.toPath(), true ) )
				{
					syncState = "OFFLINE";
					releaseAbandonedStart();
					setDashboardFailure(
							lazy( "The latest copy could not be downloaded, so the world was not started: you would play on an old one. Download it from the «…» menu." ) );
					return;
				}
				syncState = "UP TO DATE";
				forgetRepositoryCaches();
				appendDashboardActivity( tr( "Latest copy downloaded" ) );
			}

			setDashboardPhase( Phase.STARTING, lazy( "Minecraft is loading the world. It takes a minute or two." ) );
			// Desde aqui el servidor abre los ficheros del mundo: si alguien los cambia, se dice
			app.WorldFileGuard.remember( serverOpenedDirectory.toPath() );
			WorldHealth.current().worldOpened();
			playerPresence.reset( ForgeUtils.getMaxPlayers( serverOpenedDirectory.toPath() ) );
			serverProcess = ForgeUtils.executeMinecraftServer( serverOpenedDirectory.toPath() );
			if( serverProcess == null )
				throw new IOException( "Minecraft startup command failed" );
			worldSessionDirty = true;

			SwingUtilities.invokeLater( () ->
			{
				serverIsOn = true;
				stopInProgress.set( false );
				consoleArea = dashboard.consoleArea();
				if( !consoleArea.getText().isBlank() )
					consoleArea.append( "\n" );
				consoleArea.append( "[endershare] " + tr( "Starting {0}", getServerName() ) + "\n" );
				serverWriter = ForgeUtils.configureServerWriter( serverProcess, serverWriter );
				consoleThread = ForgeUtils.getServerOutputs( serverProcess, consoleArea, this::handleServerOutputLine );
				dashboard.markServerStarted();
				refreshDashboardState();
				watchForUnexpectedExit( serverProcess );
			} );
		}
		// Throwable, no Exception: un OutOfMemoryError empujando el mundo mataba este
		// hilo sin tocar la UI, y el panel se quedaba diciendo SYNCING/PUSHING para
		// siempre sobre un arranque que ya no existia
		catch( Throwable startFailure )
		{
			app.Log.event( "SERVER_LIFECYCLE", "El arranque del servidor de Minecraft fallo", startFailure );
			releaseAbandonedStart();
			setDashboardFailure( lazy( "The world could not be started. Check that Java is installed." ) );
		}
	}

	/**
	 * El arranque se ha quedado a medias con el mundo ya reservado en GitHub: se
	 * suelta. Si no, los demas lo ven abierto por nosotros sin que haya nadie.
	 */
	private void releaseAbandonedStart()
	{
		String reserved = activeHostLockRepo;
		activeHostLockRepo = null;
		if( reserved != null )
			HostLock.release( reserved );
	}

	private void refreshNetworkAsync()
	{
		boolean canCheck = serverOpenedDirectory != null && !serverIsOn && !startInProgress.get() && !stopInProgress.get();
		if( canCheck )
			setDashboardPhase( Phase.DISCOVERING, lazy( "Checking who has it open." ) );
		// SCAN manual = quiero datos frescos YA: se invalida tambien la foto del
		// escaner de mundos suscritos y la cache del candado del mundo actual
		lastHostLockCheckMillis = 0;
		if( worldStatusScanner != null )
			worldStatusScanner.refreshNow();
		if( worldDiscovery != null )
			worldDiscovery.refreshNow();
		if( canCheck )
			new Thread( this::checkServerStatus, "endershare-network-scan" ).start();
	}

	/**
	 * Clona un mundo de GitHub que aun no esta en esta maquina. Se pide la
	 * carpeta madre y el mundo se clona dentro, en una carpeta con su nombre;
	 * al terminar entra en la lista de servers recientes como uno mas.
	 */
	private void downloadRemoteWorld( MinecraftDashboard.ServerEntry entry )
	{
		if( !TokenStore.sessionIsOpened() )
		{
			signIntoGitHub();
			return;
		}
		String repoFullName = entry.path();
		File parent = chooseFolder( tr( "Choose where to keep {0}", entry.name() ) );
		if( parent == null )
			return;
		File target = new File( parent, entry.name() );
		String[] inside = target.isDirectory() ? target.list() : null;
		if( inside != null && inside.length > 0 )
		{
			showError( tr( "That folder is taken" ), tr( "There is already something in {0}. Choose another one.", target ) );
			return;
		}
		appendDashboardActivity( tr( "Downloading {0}", entry.name() ) );
		frame.setCursor( Cursor.getPredefinedCursor( Cursor.WAIT_CURSOR ) );
		new Thread( () ->
		{
			boolean cloned = GitUtils.cloneRepoInPath( target.toPath(), repoFullName );
			SwingUtilities.invokeLater( () ->
			{
				frame.setCursor( Cursor.getDefaultCursor() );
				if( cloned )
				{
					rememberRecentServer( target );
					recentServersCache = null;
					appendDashboardActivity( tr( "{0} downloaded and ready to open", entry.name() ) );
					refreshDashboardState();
				}
				// Si no, cloneRepoInPath ya ha contado el motivo en su aviso
			} );
		}, "endershare-download-world" ).start();
	}

	/**
	 * Traida manual del mundo desde GitHub. Las condiciones van en cascada porque
	 * un pull sobre un mundo vivo lo pisaria: solo se descarga con el servidor
	 * local parado, sin ningun peer hosteando y con el repo privado ya enlazado.
	 */
	private void synchronizeNow()
	{
		do
		{
			if( serverOpenedDirectory == null )
			{
				showDashboardPage( MinecraftDashboard.Page.SERVERS );
				break;
			}
			boolean worldInUse = serverIsOn || dashboardPhase == Phase.REMOTE_HOST || dashboardPhase.isBusy();
			if( worldInUse )
			{
				showError( tr( "The world is in use" ), tr( "It can only be downloaded when nobody has it open." ) );
				break;
			}
			if( !TokenStore.sessionIsOpened() )
			{
				signIntoGitHub();
				break;
			}
			Path selectedServer = serverOpenedDirectory.toPath();
			boolean repositoryLinked = GitUtils.repoExistInPath( selectedServer ) && GitUtils.hasRemoteOrigin( selectedServer );
			if( !repositoryLinked )
			{
				showError( tr( "This world has no copy yet" ), tr( "Create it on the Backup page." ) );
				break;
			}

			selectGitHubProvider();
			setDashboardPhase( Phase.SYNCING, lazy( "Downloading the latest copy." ) );
			syncState = "PULLING";
			new Thread( () ->
			{
				if( GitUtils.pull( selectedServer ) )
				{
					syncState = "UP TO DATE";
					// Con la de GitHub en el disco ya no hay dos mundos distintos
					WorldHealth.current().settle( WorldHealth.Kind.NOT_THE_HOST );
					forgetRepositoryCaches();
					appendDashboardActivity( tr( "Latest copy downloaded" ) );
					setDashboardPhase( Phase.OFFLINE, lazy( "You have the latest copy. You can start it." ) );
				}
				else if( GitUtils.hasLocalChanges( selectedServer )
						|| GitUtils.syncState( selectedServer ) == GitUtils.SyncState.DIVERGED )
				{
					// La divergencia cuenta aunque el arbol este LIMPIO: tras un respaldo
					// rechazado quedan commits por delante sin nada sucio, y mirando solo
					// hasLocalChanges se caia al else de abajo con un "revisa tu conexion"
					// que era falso y sin ningun boton capaz de arreglarlo.
					// El usuario decide: apartar su copia a un snapshot local y traer el
					// mundo confirmado, o dejarlo todo como esta
					if( !confirmSnapshotAndTakeRemote() )
					{
						syncState = "LOCAL CHANGES";
						setDashboardPhase( Phase.OFFLINE, lazy( "Nothing was downloaded. Your changes are still here." ) );
						return;
					}
					setDashboardPhase( Phase.SYNCING, lazy( "Keeping your changes aside and downloading the latest copy." ) );
					String snapshotBranch = GitUtils.snapshotLocalChangesAndTakeRemote( selectedServer );
					if( snapshotBranch != null )
					{
						syncState = "UP TO DATE";
						WorldHealth.current().settle( WorldHealth.Kind.NOT_THE_HOST );
						forgetRepositoryCaches();
						appendDashboardActivity( snapshotBranch.isEmpty()
								? tr( "Latest copy downloaded" )
								: tr( "Latest copy downloaded. Your changes are kept in {0}", snapshotBranch ) );
						setDashboardPhase( Phase.OFFLINE, lazy( "You have the latest copy. You can start it." ) );
					}
					else
					{
						syncState = "FAILED";
						setDashboardFailure( lazy( "The copy could not be downloaded. Your changes are still here." ) );
					}
				}
				else
				{
					syncState = "FAILED";
					setDashboardFailure( lazy( "The copy could not be downloaded. Check the connection and try again." ) );
				}
			}, "endershare-manual-sync" ).start();
		} while( false );
	}

	/**
	 * Deja la copia local alineada con GitHub ANTES de respaldar o arrancar nada.
	 *
	 * <p>Es la puerta que faltaba: sin ella, un peer desfasado commiteaba su disco
	 * antes de saber que iba por detrás y creaba una divergencia que ya no se
	 * podía deshacer. Con una historia divergente no se pregunta nada — se guarda
	 * la copia local en una rama de snapshot y se trae el mundo confirmado, que es
	 * la única respuesta correcta y la que nadie puede decidir mirando un
	 * diálogo.</p>
	 *
	 * @return true si se puede seguir arrancando
	 */
	private boolean alignWithRemoteBeforeStart( Path server )
	{
		setDashboardPhase( Phase.SYNCING, lazy( "Comparing this world with the copy on GitHub." ) );
		syncState = "CHECKING";
		GitUtils.AlignmentResult alignment = GitUtils.alignWithRemote( server );

		if( !alignment.ready() )
		{
			syncState = alignment.state() == GitUtils.SyncState.UNREACHABLE ? "OFFLINE" : "FAILED";
			setDashboardFailure( lazy( "{0} The world was not started, so nobody plays on an old one.", alignment.message() ) );
			return false;
		}
		if( alignment.state() != GitUtils.SyncState.UP_TO_DATE && alignment.state() != GitUtils.SyncState.AHEAD )
		{
			syncState = "UP TO DATE";
			forgetRepositoryCaches();
			appendDashboardActivity( alignment.message() );
		}
		return true;
	}

	/** Corre fuera del EDT: el dialogo se pide con invokeAndWait y se espera la respuesta. */
	private boolean confirmSnapshotAndTakeRemote()
	{
		return Dialogs.confirm( tr( "This world has changes that were never copied" ),
				tr( "They usually come from a session that closed badly. They are kept aside on this computer and the latest copy is downloaded. Nothing is deleted." ),
				tr( "Keep them and download" ) );
	}

	/**
	 * Importa un mundo externo sobre el servidor abierto. Cascada de guardas: sin
	 * servidor, con el mundo en uso, con la carpeta mal configurada o sin
	 * confirmacion explicita del usuario no se toca nada del disco.
	 */
	private void importWorldFromDashboard()
	{
		do
		{
			if( serverOpenedDirectory == null )
			{
				showDashboardPage( MinecraftDashboard.Page.SERVERS );
				break;
			}
			boolean worldInUse = serverIsOn || dashboardPhase == Phase.REMOTE_HOST || dashboardPhase.isBusy();
			if( worldInUse )
			{
				showError( tr( "The world is in use" ), tr( "It can only be replaced when nobody has it open." ) );
				break;
			}

			JFileChooser chooser = new JFileChooser();
			chooser.setDialogTitle( tr( "Choose the folder or ZIP of the world" ) );
			chooser.setFileSelectionMode( JFileChooser.FILES_AND_DIRECTORIES );
			chooser.setAcceptAllFileFilterUsed( false );
			chooser.setFileFilter( new FileNameExtensionFilter( tr( "World folder or ZIP" ), "zip" ) );
			if( chooser.showDialog( frame, tr( "Choose" ) ) != JFileChooser.APPROVE_OPTION )
				break;

			File selectedServer = serverOpenedDirectory;
			Path target;
			try
			{
				target = WorldImportService.configuredWorldDirectory( selectedServer.toPath() );
			}
			catch( IOException invalidServer )
			{
				showError( tr( "This world is not set up properly" ), invalidServer.getMessage() );
				break;
			}
			Path source = chooser.getSelectedFile().toPath();
			// El mundo anterior no se borra, se aparta: hay que decirlo antes de aceptar
			if( !Dialogs.confirm( tr( "Replace the world of {0}?", getServerName() ),
					tr( "The one there now is not deleted: it is kept in the world-import-backups folder." ), tr( "Import" ) ) )
				break;

			importWorldInBackground( source, selectedServer );
		} while( false );
	}

	/** Importacion propiamente dicha, fuera del EDT: copia ficheros y puede tardar. */
	private void importWorldInBackground( Path source, File selectedServer )
	{
		setDashboardPhase( Phase.IMPORTING, lazy( "Checking and copying the world." ) );
		new Thread( () ->
		{
			WorldImportService.ImportResult result = WorldImportService.importWorld( source, selectedServer.toPath() );
			if( result.success() )
			{
				worldSessionDirty = true;
				if( GitUtils.repoExistInPath( selectedServer.toPath() ) )
					syncState = "LOCAL CHANGES";
				appendDashboardActivity( tr( "World imported. The previous one is kept aside" ) );
				setDashboardPhase( Phase.OFFLINE, lazy( "The new world is in place. You can start it." ) );
			}
			else
			{
				setDashboardFailure( lazy( "The world could not be imported: {0}", result.message() ) );
			}
		}, "endershare-world-import" ).start();
	}

	private void openModsFolderFromDashboard()
	{
		if( serverOpenedDirectory == null )
			return;
		Path mods = serverOpenedDirectory.toPath().resolve( "mods" );
		if( !ZipUtils.existsDirectory( mods ) )
			ZipUtils.createDirectory( mods );
		ForgeUtils.openModsFolder( serverOpenedDirectory.toPath() );
	}

	private void openSelectedServerFolder()
	{
		if( serverOpenedDirectory == null )
			return;
		try
		{
			if( Desktop.isDesktopSupported() )
				Desktop.getDesktop().open( serverOpenedDirectory );
			else
				showError( tr( "The folder could not be opened" ), serverOpenedDirectory.toString() );
		}
		catch( IOException openFailure )
		{
			app.Log.event( "UI", "La carpeta del servidor no pudo abrirse en el escritorio", openFailure );
			showError( tr( "The folder could not be opened" ), serverOpenedDirectory.toString() );
		}
	}

	/**
	 * Guarda los ajustes locales del servidor abierto. Son ficheros del mundo
	 * (server.properties, user_jvm_args.txt): escribirlos con el mundo vivo los
	 * dejaria descuadrados respecto al proceso en marcha, de ahi las guardas.
	 */
	private void saveServerSettingsFromDashboard( MinecraftDashboard.SettingsDraft settings )
	{
		do
		{
			if( serverOpenedDirectory == null )
			{
				dashboard.showSettingsResult( false, tr( "Open a world first." ) );
				break;
			}
			boolean worldInUse = serverIsOn || dashboardPhase == Phase.REMOTE_HOST || dashboardPhase.isBusy();
			if( worldInUse )
			{
				dashboard.showSettingsResult( false, tr( "Stop the world to change this." ) );
				break;
			}
			try
			{
				Path server = serverOpenedDirectory.toPath();
				ForgeUtils.setServerRAMAlloc( server, settings.ram() );
				ForgeUtils.setServerPortChecked( server, settings.port() );
				ForgeUtils.setMaxPlayers( server, settings.maxPlayers() );
				ForgeUtils.setNetworkNameChecked( settings.networkName() );
				networkName = settings.networkName();
				actualServerPort = settings.port();
				playerPresence.reset( settings.maxPlayers() );
				GitUtils.setAutoSaveInterval( settings.autoSaveSeconds() );
				applyPublicUrlToggle( settings.publicUrl() );
				dashboard.showSettingsResult( true, tr( "Saved" ) );
				refreshDashboardState();
				refreshNetworkAsync();
			}
			catch( Exception saveFailure )
			{
				// "Ram exceeded" es el codigo que lanza ForgeUtils; se traduce a un mensaje
				// que explique al usuario que puede hacer al respecto
				boolean ramExceeded = "Ram exceeded".equalsIgnoreCase( saveFailure.getMessage() );
				String message = ramExceeded
						? tr( "This computer does not have that much memory." )
						: saveFailure.getMessage();
				dashboard.showSettingsResult( false, message == null ? tr( "It could not be saved." ) : message );
			}
		} while( false );
	}

	private void createRepositoryFromDashboard()
	{
		lastAutomaticBackupAttempt = null;
		configurePrivateBackupAsync( true );
	}

	/**
	 * Lanza el alta unica del repositorio privado sin bloquear Swing. Devuelve si
	 * hay un alta en marcha, para que quien llame sepa que no debe encadenar otra
	 * operacion de red encima.
	 *
	 * Salida unica: la cascada de guardas descarta, por este orden, que no haya
	 * nada que respaldar, que ya este respaldado, que el mundo este en uso, que
	 * haya otra operacion ocupando el dashboard, que sea un reintento automatico
	 * ya fallado y, por ultimo, que otro hilo se haya adelantado.
	 */
	private boolean configurePrivateBackupAsync( boolean userRequested )
	{
		boolean result = false;
		do
		{
			if( serverOpenedDirectory == null || !TokenStore.sessionIsOpened() || !isGitHubSelected() )
				break;

			Path selectedServer = serverOpenedDirectory.toPath().toAbsolutePath().normalize();
			boolean alreadyLinked = GitUtils.repoExistInPath( selectedServer ) && GitUtils.hasRemoteOrigin( selectedServer );
			// Enlazado no hay alta que hacer, salvo que se pida reintentar una copia fallida
			if( alreadyLinked && !userRequested )
				break;

			if( serverIsOn || dashboardPhase == Phase.REMOTE_HOST )
			{
				// Solo se avisa si lo pidio el usuario: el intento automatico es silencioso
				if( userRequested )
					showError( tr( "The world is in use" ), tr( "The first copy is made when nobody has it open." ) );
				break;
			}
			if( dashboardPhase.isBusy() && !privateBackupSetupInProgress.get() )
				break;
			// El intento automatico no se repite sobre la misma carpeta: si fallo una vez,
			// insistir en cada refresco solo genera llamadas a GitHub en bucle
			if( !userRequested && selectedServer.equals( lastAutomaticBackupAttempt ) )
				break;
			if( !privateBackupSetupInProgress.compareAndSet( false, true ) )
			{
				// Otro hilo ya lo esta montando: hay alta en curso, aunque no la nuestra
				result = true;
				break;
			}

			lastAutomaticBackupAttempt = selectedServer;
			selectGitHubProvider();
			syncState = "INITIALIZING";
			setDashboardPhase( Phase.SYNCING, alreadyLinked ? lazy( "Copying the world to GitHub." )
					: lazy( "Making the first private copy on GitHub." ) );
			String serverName = selectedServer.getFileName().toString();
			startPrivateBackupThread( selectedServer, serverName );
			result = true;
		} while( false );
		return result;
	}

	/** Preguntar por ellas son varias llamadas: con unos minutos de antiguedad la lista vale igual. */
	private static final long COPIES_FRESH_MILLIS = 5 * 60 * 1000L;
	private String copiesRepository               = null;
	private long copiesAskedMillis                = 0;

	private void findEarlierCopies()
	{
		String repository = serverOpenedDirectory == null || !TokenStore.sessionIsOpened() ? null : repoFullNameForPath( serverOpenedDirectory.getAbsolutePath() );
		boolean sameWorld = java.util.Objects.equals( repository, copiesRepository );
		if( sameWorld && System.currentTimeMillis() - copiesAskedMillis < COPIES_FRESH_MILLIS )
			return;
		copiesRepository  = repository;
		copiesAskedMillis = System.currentTimeMillis();
		if( repository == null )
		{
			dashboard.showCopies( List.of(), "" );
			return;
		}
		if( !sameWorld )
			dashboard.showCopies( null, "" );
		new Thread( () ->
		{
			List<jgit.WorldCopies.Copy> found = List.of();
			String problem = "";
			try
			{
				found = jgit.WorldCopies.of( repository );
			}
			catch( Exception unanswered )
			{
				app.Log.event( "GIT_BACKUP", "No se pudieron pedir las copias de " + repository, unanswered );
				problem = tr( "They could not be read: {0}.", app.Failure.of( unanswered ).what() );
				copiesAskedMillis = 0;
			}
			List<jgit.WorldCopies.Copy> shown = found;
			String told = problem;
			SwingUtilities.invokeLater( () ->
			{
				if( repository.equals( copiesRepository ) )
					dashboard.showCopies( shown, told );
			} );
		}, "endershare-copies" ).start();
	}

	/**
	 * Vuelve a una copia: alinear, coger el mundo, ponerla encima y soltarlo. Con el
	 * mismo cuidado que arrancar, porque sube un mundo que los demas recibiran.
	 */
	private void goBackToCopy( jgit.WorldCopies.Copy copy )
	{
		if( serverIsOn || dashboardPhase.isBusy() || dashboardPhase == Phase.REMOTE_HOST || serverOpenedDirectory == null
				|| startInProgress.get() || stopInProgress.get() )
			return;
		String moment = view.components.When.exactly( copy.at() );
		if( !Dialogs.confirmDanger( tr( "Go back to the copy of {0}?", moment ),
				tr( "What was played afterwards leaves the world, for everyone. It is not deleted: the copy of now stays in this list and you can come back to it. Mods and settings do not change." ),
				tr( "Go back" ) ) )
			return;
		// La misma llave que arrancar: mientras se vuelve no se arranca, no se cierra y no
		// se mira quien lo tiene abierto
		if( !startInProgress.compareAndSet( false, true ) )
			return;
		Path server       = serverOpenedDirectory.toPath();
		String repository = GitUtils.remoteRepoFullName( server );
		new Thread( () ->
		{
			try
			{
				if( !alignWithRemoteBeforeStart( server ) || !acquireHostLockForStart( repository ) )
					return;
				if( !alignWithRemoteBeforeStart( server ) )
				{
					releaseAbandonedStart();
					return;
				}
				setDashboardPhase( Phase.SYNCING, lazy( "Going back to the copy of {0}.", moment ) );
				GitUtils.BackupPushResult gone = jgit.WorldCopies.goBackTo( server, copy );
				// Solo se suelta si GitHub lo tiene todo: si no, otro lo abriria sobre el viejo
				boolean isAllInGitHub = gone.success() || !GitUtils.hasLocalChanges( server ) && GitUtils.syncState( server ) == GitUtils.SyncState.UP_TO_DATE;
				if( isAllInGitHub )
					releaseAbandonedStart();
				// «Failed» es lo que enseña el boton de reintentar, y al copiar bien se suelta el mundo
				syncState = isAllInGitHub ? "UP TO DATE" : "FAILED";
				copiesAskedMillis = 0;
				forgetRepositoryCaches();
				if( gone.success() )
				{
					appendDashboardActivity( tr( "The world is back to the copy of {0}", moment ) );
					setDashboardPhase( Phase.OFFLINE, lazy( "The world is as it was {0}. You can start it.", moment ) );
				}
				else
					setDashboardFailure( gone.message() );
				SwingUtilities.invokeLater( this::findEarlierCopies );
			}
			catch( Throwable goingBackFailed )
			{
				app.Log.event( "SERVER_LIFECYCLE", "Volver a una copia fallo", goingBackFailed );
				setDashboardFailure( lazy( "It could not go back: {0}. The world is as it was.", app.Failure.of( goingBackFailed ).what() ) );
			}
			finally
			{
				startInProgress.set( false );
			}
		}, "endershare-go-back" ).start();
	}

	private static boolean isWorldInOurName( Path server )
	{
		String repo = GitUtils.hasRemoteOrigin( server ) ? GitUtils.remoteRepoFullName( server ) : null;
		return repo != null && HostLock.readStatus( repo ).mine();
	}

	/** Alta del repositorio privado en su propio hilo: crea el repo y hace el push inicial. */
	private void startPrivateBackupThread( Path selectedServer, String serverName )
	{
		new Thread( () ->
		{
			// Si el mundo sigue a nuestro nombre, la copia que falto es la del ultimo
			// host y manda; si no, primero hay que saber si alguien ha jugado despues
			String repo = GitUtils.hasRemoteOrigin( selectedServer ) ? GitUtils.remoteRepoFullName( selectedServer ) : null;
			boolean ours = isWorldInOurName( selectedServer );
			GitUtils.SyncState against = repo == null || ours ? GitUtils.SyncState.UP_TO_DATE : GitUtils.syncState( selectedServer );
			if( against == GitUtils.SyncState.BEHIND || against == GitUtils.SyncState.DIVERGED )
			{
				privateBackupSetupInProgress.set( false );
				syncState = "LOCAL CHANGES";
				setDashboardFailure( lazy( "Someone has played since your last copy, so nothing was changed. If you download theirs, yours is kept aside." ) );
				return;
			}
			GitUtils.PrivateBackupSetupResult result = GitUtils.configurePrivateBackup( selectedServer, serverName, ours );
			privateBackupSetupInProgress.set( false );
			if( result.success() && ours )
				HostLock.release( repo );
			if( result.success() )
			{
				syncState = "UP TO DATE";
				forgetRepositoryCaches();
				appendDashboardActivity( result.message() );
				setDashboardPhase( Phase.OFFLINE, lazy( "The world is copied to GitHub." ) );
				refreshNetworkAsync();
			}
			else
			{
				syncState = "FAILED";
				setDashboardFailure( lazy( "The copy on GitHub failed: {0} The world is safe on this computer.", result.message() ) );
			}
		}, "endershare-private-backup-setup" ).start();
	}

	private void selectGitHubProvider()
	{
		if( "GitHub".equals( cloudProviderInUse ) )
			return;
		cloudProviderInUse = "GitHub";
		ZipUtils.createOrModiFyPropertiesFile( "cloudProviderInUse", cloudProviderInUse, CLOUD_PROVIDER_IN_USE_PATH );
	}

	private void setDashboardFailure( Object message )
	{
		dashboardError = message;
		dashboardPhase = Phase.ERROR;
		dashboardPhaseDetail = message;
		refreshDashboardState();
		appendDashboardActivity( message.toString() );
	}

	private static void showError( String title, String message )
	{
		Dialogs.error( title, message );
	}

	private String activityLine( String message )
	{
		return java.time.LocalTime.now().format( java.time.format.DateTimeFormatter.ofPattern( "HH:mm" ) ) + "  " + message;
	}

	/** Mantiene las escrituras del registro de actividad en el EDT: las llaman hilos de fondo. */
	public void appendDashboardActivity( String message )
	{
		if( dashboard == null )
			return;
		Runnable update = () -> dashboard.appendActivity( activityLine( message ) );
		if( SwingUtilities.isEventDispatchThread() )
			update.run();
		else
			SwingUtilities.invokeLater( update );
	}

	private final java.util.concurrent.ExecutorService remoteRosterRefreshExecutor = java.util.concurrent.Executors
			.newSingleThreadExecutor( runnable ->
			{
				Thread worker = new Thread( runnable, "endershare-remote-roster-refresh" );
				worker.setDaemon( true );
				return worker;
			} );
	private final java.util.concurrent.atomic.AtomicBoolean remoteRosterRefreshRunning = new java.util.concurrent.atomic.AtomicBoolean(
			false );

	private void configurePlayerPolling()
	{
		playerRefreshTimer = new javax.swing.Timer( 10_000, event ->
		{
			if( serverIsOn && dashboardPhase == Phase.ONLINE )
				requestPlayerList();
			else if( dashboardPhase == Phase.REMOTE_HOST )
			{
				// Un solo worker reutilizado y sin apilar ticks si la red va lenta
				if( remoteRosterRefreshRunning.compareAndSet( false, true ) )
				{
					remoteRosterRefreshExecutor.submit( () ->
					{
						try
						{
							checkServerStatus();
						}
						finally
						{
							remoteRosterRefreshRunning.set( false );
						}
					} );
				}
			}
		} );
		playerRefreshTimer.setInitialDelay( 2_000 );
		playerRefreshTimer.start();
	}

	private void handleServerOutputLine( String line )
	{
		if( playerPresence.acceptLine( line ) )
			refreshDashboardState();
		if( line != null && line.contains( "Done" ) )
			requestPlayerList();
	}

	private void requestPlayerList()
	{
		if( serverIsOn && serverProcess != null && serverWriter != null )
		{
			ForgeUtils.sendCommand( "list", serverProcess, serverWriter );
		}
	}

	/**
	 * Carga util compacta que se devuelve a los peers durante el descubrimiento. El
	 * formato es aditivo (;CLAVE=valor) para que una version vieja del cliente
	 * ignore lo que no conoce en vez de romperse, y la lista se capa a 80 nombres
	 * porque va en un unico datagrama UDP.
	 */
	public String playerDiscoveryPayload()
	{
		PlayerPresenceTracker.Snapshot presence = playerPresence.snapshot();
		String players = presence.players().stream().limit( 80 ).collect( java.util.stream.Collectors.joining( "," ) );
		return ";ONLINE=" + presence.onlineCount() + ";MAX=" + presence.maxPlayers() + ";PLAYERS=" + players;
	}

	private void saveAndClose()
	{
		if( privateBackupSetupInProgress.get() )
		{
			Dialogs.info( tr( "The first copy is still uploading" ), tr( "Wait for it to finish before closing." ) );
			return;
		}
		if( startInProgress.get() )
		{
			Dialogs.info( tr( "The world is getting ready" ), tr( "Wait for it to finish before closing." ) );
			return;
		}
		// Una parada en marcha ya esta copiando: otra copia a la vez chocaria con ella.
		// Se cierra sola en cuanto acabe
		if( stopInProgress.get() )
		{
			closeAfterStop = true;
			return;
		}
		if( !closeInProgress.compareAndSet( false, true ) )
			return;
		frame.setCursor( Cursor.getPredefinedCursor( Cursor.WAIT_CURSOR ) );
		Process processToStop = serverIsOn ? serverProcess : null;
		if( processToStop != null )
		{
			stopInProgress.set( true );
			setDashboardPhase( Phase.STOPPING, lazy( "Saving the world before closing." ) );
			// Mismo desmontaje que el boton STOP: sin esto la X dejaba el tunel
			// vivo y el mundo marcado como hosteado
			stopHostServices();
			stopPlayitTunnel();
		}

		new Thread( () ->
		{
			try
			{
				if( processToStop != null )
				{
					GitUtils.stopAutoSaveAndWait();
					ForgeUtils.sendCommand( "/stop", processToStop, serverWriter );
					processToStop.waitFor();
					serverIsOn = false;
					settleStoppedWorld();
				}
			}
			catch( InterruptedException interrupted )
			{
				Thread.currentThread().interrupt();
				cancelCloseAfterBackupFailure( tr( "The stop was interrupted." ) );
				return;
			}

			// Sin server arrancado y con el repo limpio no hay nada que salvar:
			// cerrar la app debe ser instantaneo, no un ciclo de backup vacio.
			// El status de JGit recorre el mundo ENTERO (minutos en discos lentos):
			// solo se consulta si esta sesion llego a tocar el mundo
			boolean somethingToSave = processToStop != null
					|| (worldSessionDirty && serverOpenedDirectory != null && worldHasUnsavedChanges());
			GitUtils.PrivateBackupSetupResult backup = null;
			if( somethingToSave && serverOpenedDirectory != null && isGitHubSelected() )
			{
				setDashboardPhase( Phase.SAVING, lazy( "Copying the world to GitHub before closing." ) );
				if( TokenStore.sessionIsOpened() )
				{
					// Manda si el server de esta sesion acaba de parar o si el mundo sigue a
					// nuestro nombre. Si no, otro ha podido jugar despues: se alinea primero
					boolean ours = processToStop != null || isWorldInOurName( serverOpenedDirectory.toPath() );
					backup = GitUtils.configurePrivateBackup( serverOpenedDirectory.toPath(), getServerName(), ours );
				}
				else
				{
					backup = new GitUtils.PrivateBackupSetupResult( false, false, false,
							tr( "The GitHub session has expired. Sign in again." ) );
				}
			}

			if( backup != null && !backup.success() )
			{
				String failureMessage = backup.message();
				boolean exitAnyway = confirmExitWithoutBackup( failureMessage );
				if( !exitAnyway )
				{
					cancelCloseAfterBackupFailure( failureMessage );
					return;
				}
			}
			else if( backup != null )
			{
				syncState = "UP TO DATE";
				forgetRepositoryCaches();
				appendDashboardActivity( backup.message() );
				// La ventana se va a cerrar: en su franja no lo veria nadie
				WorldHealth.current().lines().stream().filter( line -> line.kind() == WorldHealth.Kind.OTHER_COPY )
						.forEach( line -> Dialogs.info( tr( "There is another copy of this world" ), line.what() ) );
			}

			String lockRepo = activeHostLockRepo;
			// Sin copia confirmada el mundo no se libera: otro lo abriria sobre el viejo
			if( processToStop != null && lockRepo != null && (backup == null || backup.success()) )
			{
				if( HostLock.release( lockRepo ) )
					appendDashboardActivity( tr( "The world is free for the others" ) );
				activeHostLockRepo = null;
			}

			SwingUtilities.invokeLater( () ->
			{
				// Si el cierre viene de una actualizacion, el instalador se lanza como
				// proceso independiente justo antes de morir: sobrevive al exit y para
				// cuando copia ficheros la app ya no bloquea nada
				java.nio.file.Path installerToLaunch = pendingInstallerToLaunch;
				if( installerToLaunch != null )
					app.SelfUpdater.launchInstaller( installerToLaunch );
				frame.dispose();
				System.exit( 0 );
			} );
		}, "endershare-save-and-close" ).start();
	}

	private volatile java.nio.file.Path pendingInstallerToLaunch = null;

	/**
	 * true si ESTA sesion arranco el servidor o importo un mundo: solo entonces el
	 * cierre paga el status completo del repo. Restos de sesiones anteriores se
	 * resuelven por el flujo del mundo (START hace backup, PULL ofrece rescate).
	 */
	private volatile boolean worldSessionDirty = false;

	/** El cierre solo hace backup si hay algo que salvar; ante la duda, se salva. */
	private boolean worldHasUnsavedChanges()
	{
		// Una copia rechazada deja todo guardado en este ordenador y nada en GitHub: git lo ve limpio
		if( "FAILED".equals( syncState ) )
			return true;
		boolean changed = true;
		try (org.eclipse.jgit.api.Git git = org.eclipse.jgit.api.Git.open( serverOpenedDirectory ))
		{
			changed = !git.status().call().isClean();
		}
		catch( Exception statusFailure )
		{
			// Si no se puede saber, mejor un backup de mas que datos perdidos
			changed = true;
		}
		return changed;
	}

	private boolean confirmExitWithoutBackup( String failureMessage )
	{
		return Dialogs.confirmDanger( tr( "The copy did not reach GitHub" ),
				tr( "The world is saved on this computer, but the others will not have what you just played." ) + "\n\n" + failureMessage,
				tr( "Close anyway" ) );
	}

	private void cancelCloseAfterBackupFailure( String message )
	{
		closeInProgress.set( false );
		stopInProgress.set( false );
		syncState = "FAILED";
		serverProcess = null;
		serverWriter = null;
		serverIsOn = false;
		if( consoleThread != null )
			consoleThread.interrupt();
		if( responder != null )
			responder.closeListeningSocket();
		playerPresence.reset( serverOpenedDirectory == null ? 20 : ForgeUtils.getMaxPlayers( serverOpenedDirectory.toPath() ) );
		ownAddress = null;
		setDashboardFailure( lazy( "The world is safe on this computer, but the copy on GitHub failed: {0}", message ) );
		SwingUtilities.invokeLater( () ->
		{
			frame.setCursor( Cursor.getDefaultCursor() );
			if( dashboard != null )
				dashboard.markServerStopped();
		} );
	}

	public static void checkIfExistsDataFolder()
	{
		try
		{
			Files.createDirectories( app.AppPaths.data() );
			// Probar escritura real por si el home estuviera restringido
			Path probe = app.AppPaths.dataFile( ".write-probe" );
			Files.writeString( probe, "ok" );
			Files.deleteIfExists( probe );
		}
		catch( IOException cannotWrite )
		{
			Dialogs.error( tr( "Endershare cannot save its data" ), tr( "Check the permissions of {0}", app.AppPaths.data() ) );
		}
	}

	/**
	 * Ultimo tramo de la ruta del servidor abierto. Se separa a mano y no con
	 * File.getName() porque el separador depende de la maquina donde se guardo la
	 * ruta, no de la que la esta leyendo.
	 */
	public static String getServerName()
	{
		String result = "No server";
		do
		{
			if( serverOpenedDirectory == null )
				break;
			String directoryPath = serverOpenedDirectory.toString();
			String separator = directoryPath.contains( "\\" ) ? "\\" : "/";
			int lastSeparator = directoryPath.lastIndexOf( separator );
			result = directoryPath.substring( lastSeparator + 1, directoryPath.length() );
		} while( false );
		return result;
	}

	public static boolean isGitHubSelected()
	{
		return "GitHub".equals( cloudProviderInUse );
	}

	public void turnOffServer()
	{
		if( !serverIsOn || serverProcess == null || !stopInProgress.compareAndSet( false, true ) )
			return;
		frame.setCursor( Cursor.getPredefinedCursor( Cursor.WAIT_CURSOR ) );
		setDashboardPhase( Phase.STOPPING, lazy( "Minecraft is saving the world." ) );
		stopHostServices();
		stopPlayitTunnel();
		new Thread( () ->
		{
			// Esperar al guardado en curso puede tardar lo que tarde una subida: fuera
			// del hilo de la interfaz, que si no se queda congelada
			GitUtils.stopAutoSaveAndWait();
			ForgeUtils.sendCommand( "/stop", serverProcess, serverWriter );
			try
			{
				serverProcess.waitFor();
			}
			catch( InterruptedException interrupted )
			{
				// Se restaura la marca de interrupcion: este hilo no es el dueño de la
				// politica de cancelacion y quien lo lance debe poder verla
				Thread.currentThread().interrupt();
				app.Log.event( "SERVER_LIFECYCLE", "La espera al cierre del server fue interrumpida", interrupted );
				stopInProgress.set( false );
				setDashboardFailure( lazy( "The stop was interrupted." ) );
				return;
			}
			finishStop( null );
		}, "endershare-dashboard-stop" ).start();
	}

	/** Para el mundo y, con la copia hecha, lo vuelve a arrancar. */
	public void restartServer()
	{
		restartAfterStop = true;
		turnOffServer();
	}

	/**
	 * Vigila que el server no se cierre por su cuenta: porque falla, o porque un
	 * operador escribe «/stop» dentro del juego. Nadie lo miraba, y el panel seguia
	 * diciendo que el mundo estaba en marcha, sin copia y ocupado para los demas,
	 * hasta reiniciar la aplicacion.
	 */
	private void watchForUnexpectedExit( Process process )
	{
		process.onExit().thenAccept( ended ->
		{
			if( ended != serverProcess || !stopInProgress.compareAndSet( false, true ) )
				return;
			app.Log.event( "SERVER_LIFECYCLE", "El server se cerro por su cuenta con codigo " + ended.exitValue() );
			stopHostServices();
			stopPlayitTunnel();
			GitUtils.stopAutoSaveAndWait();
			// Codigo 0 es un cierre limpio (alguien escribio /stop en el juego), salvo que
			// no llegara a cargar: sin aceptar la licencia, por ejemplo, tambien sale con 0
			boolean neverLoaded = dashboardPhase == Phase.STARTING;
			finishStop( ended.exitValue() == 0 && !neverLoaded ? null
					: lazy( "Minecraft closed by itself (code {0}). The last lines of the console say why.", ended.exitValue() ) );
		} );
	}

	/** Nadie escribe ya en el mundo: se arregla lo que otro cambio por debajo y se deja de vigilar. */
	private static void settleStoppedWorld()
	{
		WorldHealth.current().worldClosed();
		if( serverOpenedDirectory != null )
			GitUtils.settleChangedFiles( serverOpenedDirectory.toPath() );
	}

	/**
	 * Lo que va detras de un server ya muerto, lo haya parado quien lo haya parado:
	 * copia confirmada, mundo libre para los demas e interfaz en reposo.
	 *
	 * @param crash motivo si se cerro mal, o null
	 */
	private void finishStop( app.Texts.Message crash )
	{
		settleStoppedWorld();
		setDashboardPhase( Phase.SAVING, lazy( "Copying the world to GitHub." ) );
		boolean copied = true;
		String message = tr( "World saved" );
		if( isGitHubSelected() )
		{
			// El server que acaba de parar era el nuestro: copia con autoridad de host
			GitUtils.PrivateBackupSetupResult backup;
			try
			{
				backup = TokenStore.sessionIsOpened()
						? GitUtils.configurePrivateBackup( serverOpenedDirectory.toPath(), getServerName(), true )
						: new GitUtils.PrivateBackupSetupResult( false, false, false, tr( "The GitHub session has expired. Sign in again." ) );
			}
			// Throwable: quedarse sin memoria subiendo el mundo no es Exception, y dejaba
			// el panel en «Guardando» para siempre
			catch( Throwable copyFailure )
			{
				app.Log.event( "SERVER_LIFECYCLE", "La copia de parada fallo", copyFailure );
				backup = new GitUtils.PrivateBackupSetupResult( false, false, false, tr( "Something went wrong, try again." ) );
			}
			copied = backup.success();
			message = backup.message();
			syncState = copied ? "UP TO DATE" : "FAILED";
			forgetRepositoryCaches();
		}
		// Sin copia confirmada sigue a nuestro nombre: otro lo abriria sobre el viejo
		if( copied && isGitHubSelected() && TokenStore.sessionIsOpened() && serverOpenedDirectory != null )
		{
			String lockRepo = GitUtils.remoteRepoFullName( serverOpenedDirectory.toPath() );
			if( lockRepo != null )
			{
				// Tras la copia confirmada el mundo queda libre al instante
				appendDashboardActivity( HostLock.release( lockRepo )
						? tr( "The world is free for the others" )
						: tr( "GitHub could not be told that the world is free. The others will see it in a few minutes" ) );
			}
		}
		activeHostLockRepo = null;
		if( cloudProvider != null && cloudProvider.getProviderName().equals( cloudProviderInUse ) && cloudProvider.isSessionOpened()
				&& cloudProvider.hasRemoteServerFolder() )
		{
			ZipUtils.createZip( serverOpenedDirectory.toPath(), ZipUtils.BACKUPS_ZIPS_FOLDER );
			cloudProvider.uploadServerBackup( ZipUtils.BACKUPS_ZIPS_FOLDER );
		}

		if( consoleThread != null )
			consoleThread.interrupt();
		serverProcess = null;
		boolean backupSucceeded = copied;
		String backupMessage = message;
		SwingUtilities.invokeLater( () ->
		{
			serverWriter = null;
			serverIsOn = false;
			ownAddress = null;
			playerPresence.reset( serverOpenedDirectory == null ? 20 : ForgeUtils.getMaxPlayers( serverOpenedDirectory.toPath() ) );
			if( responder != null )
				responder.closeListeningSocket();
			dashboard.markServerStopped();
			frame.setCursor( Cursor.getDefaultCursor() );
			stopInProgress.set( false );
			if( !backupSucceeded )
				setDashboardFailure( lazy( "The world is safe on this computer, but the copy on GitHub failed: {0}", backupMessage ) );
			else if( crash != null )
				setDashboardFailure( crash );
			else
			{
				appendDashboardActivity( backupMessage );
				setDashboardPhase( Phase.OFFLINE, lazy( "World saved." ) );
			}
			boolean close = closeAfterStop && backupSucceeded;
			boolean restart = restartAfterStop && backupSucceeded && crash == null;
			closeAfterStop = false;
			restartAfterStop = false;
			if( close )
				saveAndClose();
			else if( restart )
				startServerFromDashboard();
			else if( backupSucceeded && crash == null )
				refreshNetworkAsync();
		} );
	}

	/**
	 * Reclama el hosting en GitHub antes de arrancar. Un mundo sin repo remoto
	 * no tiene nada que reclamar y pasa directo: el descubrimiento UDP ya cubre
	 * ese caso dentro de la LAN virtual.
	 *
	 * <p>La direccion publica y la version se publican en la misma escritura del
	 * candado (se conocen antes de arrancar: el tunel de playit es fijo y la
	 * version esta en disco), asi el arranque cuesta un solo commit.</p>
	 */
	private boolean acquireHostLockForStart( String repoFullName )
	{
		boolean result = true;
		do
		{
			if( repoFullName == null )
				break;

			setDashboardPhase( Phase.DISCOVERING, lazy( "Checking that nobody else has it open." ) );
			publishHostDetails();
			HostLock.AcquireResult lock = HostLock.acquire( repoFullName );
			if( !lock.acquired() && lock.blockedByPeer() && lock.canTakeOver() )
			{
				// El host apuntado no contesta: relevarlo es decision de la persona
				if( askToTakeOver( lock.message() ) )
					lock = HostLock.acquire( repoFullName, true );
			}
			if( lock.acquired() )
			{
				activeHostLockRepo = repoFullName;
				appendDashboardActivity( lock.message() );
				break;
			}

			result = false;
			// Peer legitimo hosteando no es un error: se informa sin teñir de rojo el
			// dashboard. Cualquier otro motivo si es un fallo que hay que resolver
			if( lock.blockedByPeer() )
			{
				setDashboardPhase( Phase.REMOTE_HOST, lock.message() );
				Dialogs.info( tr( "Someone already has it open" ), lock.message() );
			}
			else
			{
				setDashboardFailure( lock.message() );
			}
		} while( false );
		return result;
	}

	/** Pregunta en el EDT y espera la respuesta: corre desde el hilo de arranque. */
	private boolean askToTakeOver( String situation )
	{
		return Dialogs.confirmDanger( tr( "The host does not answer" ),
				situation + "\n\n" + tr( "Open it yourself only if you are sure they are not playing: with two computers at once, one of the two games is lost." ),
				tr( "Open it anyway" ) );
	}

	// ---- FASE 10 — Servicios de hosting: autoguardado y tunel ----------------

	/**
	 * Se dispara desde el gancho "Done" de la consola: autoguardado del mundo en
	 * vivo y tunel publico. El candado ya se escribio al arrancar, con la
	 * direccion dentro; a partir de aqui la prueba de vida es el propio server
	 * contestando al ping, sin nada mas que publicar.
	 */
	public void startHostServices()
	{
		if( GitUtils.autoSaveSecondsInterval > 0 && isGitHubSelected() && TokenStore.sessionIsOpened() )
		{
			GitUtils.activeAutoSave();
		}
		startPlayitTunnelIfConfigured();
		playIfItWasAskedFor();
	}

	/**
	 * Compone la direccion publica y la version que viajan en el fichero de
	 * hosting. Los jugadores no se publican: los invitados los ven en vivo con el
	 * ping al server.
	 */
	private void publishHostDetails()
	{
		try
		{
			PlayitAgentFile agent = serverOpenedDirectory == null
					? null
					: PlayitAgentFile.load( serverOpenedDirectory.toPath() );
			// El tunel de playit manda; sin tunel se publica la IP publica del host
			// con el puerto del server, que es lo que un peer pega en Minecraft.
			// Quien elige el camino de la IP abre el puerto en su router el mismo
			String tunnel = agent != null && agent.enabled ? agent.tunnel_address : null;
			String address = app.PublicAddress.chooseAddress( tunnel,
					tunnel == null || tunnel.isBlank() ? app.PublicAddress.resolvePublicIp() : null,
					actualServerPort );
			ownAddress = address;
			HostLock.publishDetails( new HostLock.HostDetails(
					address,
					-1,
					-1,
					serverOpenedDirectory == null
							? null
							: ForgeUtils.getMinecraftVersion( serverOpenedDirectory.toPath() ) ) );
		}
		catch( Exception detailFailure )
		{
			// La direccion es cosmetica para el candado: sin ella se hostea igual
			app.Log.event( "HOST_LOCK", "No se pudo componer la foto del host", detailFailure );
		}
	}

	private static void stopHostServices()
	{
		// Sin hosting activo no hay direccion que publicar en la siguiente escritura
		HostLock.clearPublishedDetails();
	}

	/** Levanta el tunel publico opcional de playit.gg si este mundo lo tiene activado. */
	private void startPlayitTunnelIfConfigured()
	{
		if( serverOpenedDirectory == null )
			return;
		PlayitAgentFile agent = PlayitAgentFile.load( serverOpenedDirectory.toPath() );
		if( agent == null || !agent.readyToStart() )
			return;
		stopPlayitTunnel();
		String repository = activeHostLockRepo;
		activePlayitTunnel = new PlayitTunnel( agent.secret_key, actualServerPort, this::appendDashboardActivity, () -> isTakenByOther( repository ) );
		activePlayitTunnel.start();
		appendDashboardActivity( tr( "Opening the public address" ) );
	}

	/** Ante la duda no lo es: sin internet no se sabe, y entonces tampoco hay direccion que quitar. */
	private static boolean isTakenByOther( String repository )
	{
		if( repository == null )
			return false;
		HostLock.Status status = HostLock.readStatus( repository );
		return status != null && status.known() && status.locked() && !status.mine();
	}

	private static void stopPlayitTunnel()
	{
		if( activePlayitTunnel != null )
		{
			activePlayitTunnel.stop();
			activePlayitTunnel = null;
		}
	}

	/** Aplica el interruptor de la pagina de Settings sobre el estado de playit guardado por mundo. */
	private void applyPublicUrlToggle( boolean wanted )
	{
		PlayitAgentFile storedAgent = PlayitAgentFile.load( serverOpenedDirectory.toPath() );
		boolean enabledNow = storedAgent != null && storedAgent.enabled;
		if( wanted )
		{
			// Re-guardar con el toggle ya activo tambien cura un setup a medias
			// (sin secret valido o sin direccion todavia)
			if( !enabledNow || storedAgent.secret_key == null || storedAgent.tunnel_address == null )
			{
				enablePublicUrl( storedAgent );
			}
			return;
		}
		if( !enabledNow )
			return;
		storedAgent.enabled = false;
		try
		{
			storedAgent.save( serverOpenedDirectory.toPath() );
			appendDashboardActivity( tr( "Public address turned off" ) );
		}
		catch( IOException failure )
		{
			appendDashboardActivity( tr( "The public address could not be saved: {0}", failure.getMessage() ) );
		}
		stopPlayitTunnel();
	}

	/**
	 * Activa la URL publica de este mundo en un hilo de fondo: verifica el secreto
	 * guardado, reclama un agente nuevo en el navegador cuando hace falta, resuelve
	 * la direccion fija y lo persiste todo en el fichero compartido del repo.
	 *
	 * Va en segundo plano porque reclamar el agente espera a que una persona
	 * autorice en el navegador, con un margen de hasta diez minutos.
	 */
	private void enablePublicUrl( PlayitAgentFile existingAgent )
	{
		Path serverDirectory = serverOpenedDirectory.toPath();
		new Thread( () ->
		{
			PlayitAgentFile agent = existingAgent != null ? existingAgent : new PlayitAgentFile();
			agent.enabled = true;

			if( agent.secret_key != null && !PlayitTunnel.secretWorks( agent.secret_key ) )
			{
				appendDashboardActivity( tr( "playit.gg no longer accepts the saved key. Asking for a new one" ) );
				agent.secret_key = null;
				agent.tunnel_address = null;
			}

			if( agent.secret_key == null )
			{
				String claimCode = PlayitTunnel.newClaimCode();
				String claimUrl = PlayitTunnel.claimUrl( claimCode );
				SwingUtilities.invokeLater( () -> ForgeUtils.openURL( claimUrl ) );
				appendDashboardActivity( tr( "Approve the public address in the browser (no account needed): {0}", claimUrl ) );
				PlayitTunnel.ClaimOutcome outcome = PlayitTunnel.claimAgent( claimCode, 10 * 60 );
				if( !outcome.ok() )
				{
					appendDashboardActivity( tr( "playit.gg did not approve it: {0}", outcome.error() ) );
					SwingUtilities.invokeLater( MainFrame.this::refreshDashboardState );
					return;
				}
				agent.secret_key = outcome.secretKey();
			}

			try
			{
				agent.tunnel_address = PlayitTunnel.ensureTunnel( agent.secret_key );
			}
			catch( IOException tunnelFailure )
			{
				appendDashboardActivity( tr( "Approved, but the address is not ready yet: {0}", tunnelFailure.getMessage() ) );
			}
			try
			{
				agent.save( serverDirectory );
			}
			catch( IOException failure )
			{
				appendDashboardActivity( tr( "The public address could not be saved: {0}", failure.getMessage() ) );
				return;
			}
			appendDashboardActivity( agent.tunnel_address != null
					? tr( "Public address ready: {0}", agent.tunnel_address )
					: tr( "Approved. The address appears when the world starts" ) );
			if( serverIsOn )
				startPlayitTunnelIfConfigured();
			SwingUtilities.invokeLater( MainFrame.this::refreshDashboardState );
		}, "endershare-playit-claim" ).start();
	}

}
