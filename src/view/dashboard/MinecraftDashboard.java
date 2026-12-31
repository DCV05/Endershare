package view.dashboard;

import static app.Texts.tr;
import static view.dashboard.DashboardTheme.APP_BACKGROUND;
import static view.dashboard.DashboardTheme.BODY;
import static view.dashboard.DashboardTheme.FIGURE;
import static view.dashboard.DashboardTheme.HAIRLINE;
import static view.dashboard.DashboardTheme.HOVER_BACKGROUND;
import static view.dashboard.DashboardTheme.LABEL;
import static view.dashboard.DashboardTheme.PANEL_BACKGROUND;
import static view.dashboard.DashboardTheme.SIDEBAR_BACKGROUND;
import static view.dashboard.DashboardTheme.STOP;
import static view.dashboard.DashboardTheme.STOP_TINT;
import static view.dashboard.DashboardTheme.TEXT;
import static view.dashboard.DashboardTheme.TEXT_MUTED;
import static view.dashboard.DashboardTheme.TITLE;
import static view.dashboard.DashboardTheme.WARN;

import app.UiSettings;
import jgit.WorldCopies;

import view.components.Dialogs;
import view.components.FormWindow;
import view.components.Icons;
import view.components.NavItem;
import view.components.Status;
import view.components.Ui;
import view.components.UiButton;
import view.components.When;
import view.dashboard.DashboardTheme.ButtonKind;

import javax.swing.BorderFactory;
import javax.swing.DefaultListCellRenderer;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.JProgressBar;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.JViewport;
import javax.swing.ScrollPaneConstants;
import javax.swing.Scrollable;
import javax.swing.Timer;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Container;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Rectangle;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * La interfaz de Endershare, montada con las piezas de Innotraz
 * ({@code view.components}): menu a la izquierda, titulo con su accion, cifras,
 * bloques y tablas.
 *
 * A proposito no contiene ni una linea de Minecraft, Git o red: MainFrame le
 * pasa el estado real y las acciones, y esta clase solo decide como se ve. Esa
 * separacion es la que permite probar la vista sin levantar un servidor.
 *
 * El flujo es unidireccional: MainFrame construye un {@link State} completo y
 * llama a {@link #setState}, que repinta todas las paginas. No hay estado
 * mutable propio salvo lo que la persona esta editando sin guardar.
 *
 * Idiomas: lo fijo se registra con {@link #bind} al crearlo y se vuelve a
 * escribir al cambiar de idioma; lo que depende del estado se escribe siempre en
 * los {@code update…}.
 */
public final class MinecraftDashboard extends JPanel
{

	// ---- FASE 1 — Contratos: paginas, fases, estado y acciones --------------

	public enum Page
	{
		SERVERS, OVERVIEW, MODS, BACKUPS, NETWORK, CONSOLE, SETTINGS, PREFERENCES;

		public String title()
		{
			return switch( this )
			{
				case SERVERS -> tr( "Worlds" );
				case OVERVIEW -> tr( "Overview" );
				case MODS -> tr( "Mods" );
				case BACKUPS -> tr( "Backup" );
				case NETWORK -> tr( "Connection" );
				case CONSOLE -> tr( "Console" );
				case SETTINGS -> tr( "Settings" );
				case PREFERENCES -> tr( "Preferences" );
			};
		}

		private Icons icon()
		{
			return switch( this )
			{
				case SERVERS -> Icons.WORLDS;
				case OVERVIEW -> Icons.OVERVIEW;
				case MODS -> Icons.MODS;
				case BACKUPS -> Icons.BACKUPS;
				case NETWORK -> Icons.CONNECTION;
				case CONSOLE -> Icons.CONSOLE;
				case SETTINGS -> Icons.SETTINGS;
				case PREFERENCES -> Icons.PREFERENCES;
			};
		}
	}

	public enum Phase
	{
		NO_SERVER( Status.NONE ), DISCOVERING( Status.BUSY ), OFFLINE( Status.NONE ), REMOTE_HOST( Status.OK ), SYNCING( Status.BUSY ),
		IMPORTING( Status.BUSY ), STARTING( Status.BUSY ), ONLINE( Status.OK ), STOPPING( Status.BUSY ), SAVING( Status.BUSY ),
		ERROR( Status.BAD );

		private final Status status;

		Phase( Status status )
		{
			this.status = status;
		}

		public Status status()
		{
			return status;
		}

		public String label()
		{
			return switch( this )
			{
				case NO_SERVER -> tr( "No world open" );
				case DISCOVERING -> tr( "Checking" );
				case OFFLINE -> tr( "Stopped" );
				case REMOTE_HOST -> tr( "Open on another computer" );
				case SYNCING -> tr( "Syncing" );
				case IMPORTING -> tr( "Importing" );
				case STARTING -> tr( "Starting" );
				case ONLINE -> tr( "Running" );
				case STOPPING -> tr( "Stopping" );
				case SAVING -> tr( "Saving" );
				case ERROR -> tr( "Needs attention" );
			};
		}

		public boolean isBusy()
		{
			return status == Status.BUSY;
		}
	}

	/** Que es cada fila de la lista de mundos, que decide lo que se puede hacer con ella. */
	public enum Kind
	{
		/** Carpeta de este ordenador lista para arrancar. */
		LOCAL,
		/** Carpeta de este ordenador sin nada que arrancar dentro. */
		BROKEN,
		/** Mundo propio que solo esta en GitHub. */
		OWN_REMOTE,
		/** Mundo de otra persona que solo esta en GitHub. */
		SHARED_REMOTE,
		/** Invitacion sin aceptar. */
		INVITATION
	}

	/**
	 * Lo que se sabe de un mundo por su fichero de GitHub.
	 *
	 * @param online -1 si el host no contesta con su aforo
	 */
	public record World( boolean live, boolean mine, String host, int online, int max, String version, String address, boolean known )
	{
		public World( boolean live, boolean mine, String host, int online, int max, String version, String address )
		{
			this( live, mine, host, online, max, version, address, true );
		}

		/** GitHub no contesta: no se sabe si lo tiene alguien, y eso no es «libre». */
		public static World unknown()
		{
			return new World( false, false, null, -1, -1, null, null, false );
		}

		public static World free()
		{
			return new World( false, false, null, -1, -1, null, null );
		}

		public boolean joinable()
		{
			return live && address != null && !address.isBlank();
		}
	}

	/**
	 * @param path carpeta local, o «dueño/repositorio» si solo esta en GitHub
	 * @param world null mientras no se sepa nada de el: sin enlazar a GitHub, o sin consultar todavia
	 * @param inviter quien invita, solo en las invitaciones
	 */
	public record ServerEntry( String name, String path, String loader, Kind kind, boolean selected, World world,
			String inviter, Long invitationId )
	{
		public ServerEntry {
			name = valueOr( name, "—" );
			path = valueOr( path, "—" );
			loader = valueOr( loader, "" );
		}

		/** Mundo de este ordenador del que aun no se sabe nada por GitHub. */
		public ServerEntry( String name, String path, String loader, boolean selected )
		{
			this( name, path, loader, Kind.LOCAL, selected, null, null, null );
		}

		public boolean remoteOnly()
		{
			return kind == Kind.OWN_REMOTE || kind == Kind.SHARED_REMOTE || kind == Kind.INVITATION;
		}
	}

	/** Valores ya validados y locales a esta maquina que envia la pagina de Ajustes. */
	public record SettingsDraft( String networkName, int port, String ram, int maxPlayers, int autoSaveSeconds, boolean publicUrl )
	{
	}

	/**
	 * @param hostName quien tiene el mundo abierto, si es otra persona
	 * @param joinAddress lo que se pega en Minecraft para entrar, o vacio si no hay
	 * @param syncState codigo interno de la copia («UP TO DATE», «FAILED»…); la palabra la pone {@link #syncWord}
	 * @param lastSync ultima copia confirmada por GitHub, o null si no se sabe
	 */
	public record State(
			boolean serverLoaded,
			Phase phase,
			String phaseDetail,
			String serverName,
			String serverPath,
			String hostName,
			String joinAddress,
			String port,
			String ram,
			String networkName,
			String loader,
			List<String> connectedPlayers,
			int onlinePlayers,
			int maxPlayers,
			boolean githubAuthenticated,
			boolean repositoryLinked,
			String githubAccount,
			String repository,
			String syncState,
			Instant lastSync,
			String errorMessage,
			List<ServerEntry> recentServers )
	{
		/**
		 * Normaliza el estado entrante: lo que no se sabe es «—», nunca null ni un
		 * cero inventado. La interfaz promete no enseñar cifras falsas, y esa
		 * promesa se sostiene aqui, no en cada punto de pintado.
		 */
		public State {
			phase = phase == null ? Phase.NO_SERVER : phase;
			phaseDetail = valueOr( phaseDetail, "" );
			serverName = valueOr( serverName, "—" );
			serverPath = valueOr( serverPath, "—" );
			hostName = valueOr( hostName, "" );
			joinAddress = valueOr( joinAddress, "" );
			port = valueOr( port, "—" );
			ram = valueOr( ram, "—" );
			networkName = valueOr( networkName, "—" );
			loader = valueOr( loader, "—" );
			connectedPlayers = connectedPlayers == null ? List.of() : List.copyOf( connectedPlayers );
			// El contador nunca puede quedar por debajo de la lista real ni el maximo
			// por debajo de los conectados: un "3 de 2" en pantalla delata el fallo
			onlinePlayers = Math.max( onlinePlayers, connectedPlayers.size() );
			maxPlayers = Math.max( Math.max( 1, maxPlayers ), onlinePlayers );
			githubAccount = valueOr( githubAccount, "" );
			repository = valueOr( repository, "—" );
			syncState = valueOr( syncState, "NOT CONFIGURED" );
			errorMessage = errorMessage == null ? "" : errorMessage;
			recentServers = recentServers == null ? List.of() : List.copyOf( recentServers );
		}

		public static State empty( List<ServerEntry> recentServers )
		{
			return new State( false, Phase.NO_SERVER, null, null, null, null, null, null, null, null, null, null, 0, 20,
					false, false, null, null, null, null, null, recentServers );
		}

		private boolean backupFailed()
		{
			return "FAILED".equals( syncState );
		}
	}

	/**
	 * Todo lo que la interfaz puede pedirle al controlador. Los metodos son
	 * default y vacios a proposito: las pruebas escriben solo los que necesitan y
	 * añadir una accion nueva no rompe a ningun implementador existente.
	 */
	public interface Actions
	{
		default void createServer()
		{
		}
		default void copyNow()
		{
		}
		/** Cuelga y vuelve a llamar al servicio que da la direccion publica. */
		default void reconnectPublicAddress()
		{
		}
		/** Pide a GitHub las copias del mundo abierto; llegan con {@link #showCopies}. */
		default void findCopies()
		{
		}
		default void goBackTo( WorldCopies.Copy copy )
		{
		}
		default void openServer()
		{
		}
		default void selectServer( String path )
		{
		}
		default void playWorld( ServerEntry entry )
		{
		}
		/** Quita de la lista un mundo que solo esta en GitHub; alli no se toca. */
		default void hideWorld( ServerEntry entry )
		{
		}
		default void showHiddenWorlds()
		{
		}
		default void wantToPlay( ServerEntry entry )
		{
		}
		/** Acepta la invitacion de GitHub de la fila y la deja como un mundo mas. */
		default void acceptInvitation( ServerEntry entry )
		{
		}
		/** Clona a esta maquina un mundo de GitHub que aun no esta descargado. */
		default void downloadWorld( ServerEntry entry )
		{
		}
		default void toggleServer()
		{
		}
		/** Vuelve a mirar la red y GitHub ahora mismo, sin esperar al siguiente repaso. */
		default void refreshNetwork()
		{
		}
		default void sendLinkChat( String text )
		{
		}
		default void syncNow()
		{
		}
		default void importWorld()
		{
		}
		default void openModsFolder()
		{
		}
		/** La version de Minecraft que esta persona eligio para un mundo, o null. */
		default String rememberedVersion( java.nio.file.Path world )
		{
			return null;
		}
		default void openServerFolder()
		{
		}
		default void saveServerSettings( SettingsDraft settings )
		{
		}
		default void editOperators()
		{
		}
		default void createRepository()
		{
		}
		default void signIntoGitHub()
		{
		}
		default void signOutOfGitHub()
		{
		}
		default void inviteHost()
		{
		}
		default void sendCommand( String command )
		{
		}
		default void changeLanguage( UiSettings.Language language )
		{
		}
		default void changeTheme( UiSettings.Theme theme )
		{
		}
	}

	// ---- FASE 2 — Estado interno y componentes ------------------------------

	/** Paginas del mundo abierto, en el orden del menu. */
	private static final List<Page> SERVER_PAGES = List.of( Page.OVERVIEW, Page.MODS, Page.BACKUPS, Page.NETWORK, Page.CONSOLE, Page.SETTINGS );
	/** Columnas de la lista de mundos: nombre, tipo, quien lo tiene, estado, accion y «…». */
	private static final double[] WORLD_COLUMNS = { -2.5, -2.2, -3.3, 124, 100, 32 };
	private static final int[] AUTOSAVE_SECONDS = { 0, 5 * 60, 10 * 60, 30 * 60, 60 * 60, 2 * 60 * 60 };
	private static final int ACTIVITY_LINES = 12;
	/** El nombre de red que pone ForgeUtils cuando nadie ha elegido uno. */
	private static final String DEFAULT_NETWORK = "DefaultNetworkName";

	private final Actions actions;
	private final List<Runnable> translations = new ArrayList<>();
	private final ModsPage modsPage;
	private final CardLayout pageLayout = new CardLayout();
	private final JPanel pages = new JPanel( pageLayout );
	private final Map<Page, NavItem> navigationButtons = new EnumMap<>( Page.class );

	// Menu
	private final JLabel serverNavHeader = Ui.caption( "" );
	private final JLabel accountName = Ui.caption( "" );
	private final UiButton accountButton = new UiButton( "", ButtonKind.QUIET );

	// Cabecera comun
	private final JLabel breadcrumb = Ui.caption( "" );
	private final JLabel pageTitle = Ui.title( "" );
	private final JLabel phaseMark = Ui.text( "" );
	private final JTextArea pageNote = Ui.paragraph( "", TEXT_MUTED );
	private final UiButton primaryAction = new UiButton( "", ButtonKind.SECONDARY );
	private final UiButton playAction = new UiButton( "", ButtonKind.PRIMARY );
	private final JTextArea peopleNote = Ui.paragraph( "", TEXT_MUTED );
	private List<String> people = List.of();
	private JPanel vpnAddressRow;
	private JPanel vpnNameRow;
	private JPanel hiddenWorldsRow;
	private final JLabel hiddenWorldsCount = Ui.text( "" );
	private JPanel worldsActions;
	private JPanel serverActions;
	private JPanel errorBanner;
	private final HealthBanner healthBanner = new HealthBanner( this::remedy );
	private app.WorldHealth health = app.WorldHealth.current();
	private final JTextArea errorText = Ui.paragraph( "", TEXT );
	private final UiButton errorRetry = new UiButton( "", ButtonKind.SECONDARY );

	// Resumen
	private final Figure playersFigure = new Figure();
	private final Figure uptimeFigure = new Figure();
	private final Figure ramFigure = new Figure();
	private final Figure backupFigure = new Figure();
	private final JLabel overviewAddress = Ui.text( "" );
	private final UiButton overviewCopy = new UiButton( "", ButtonKind.SECONDARY );
	private final JTextArea connectedPlayersArea = Ui.paragraph( "", TEXT );
	private final JTextArea activityArea = Ui.paragraph( "", TEXT_MUTED );
	private boolean hasActivity;
	private boolean activityIsEmpty = true;
	private static final java.util.regex.Pattern TIMED_LINE = java.util.regex.Pattern.compile( "(\\d{2}:\\d{2})  (.*)" );
	private String repeatedActivity;
	private String repeatedSince;
	private int activityRepeats;

	// Copia
	private final JLabel backupAccount = Ui.text( "" );
	private final JLabel backupRepository = Ui.text( "" );
	private final JLabel backupState = Ui.text( "" );
	private final JLabel backupLast = Ui.text( "" );
	private final JLabel backupNext = Ui.text( "" );
	private final JLabel updatesState = Ui.text( "" );
	private JPanel backupNextRow;
	private final JPanel copiesList = Ui.stack( 0 );
	private final UiButton copiesRetry = new UiButton( "", ButtonKind.SECONDARY );
	private List<WorldCopies.Copy> copies;
	private String copiesProblem = "";
	private List<Object> renderedCopies = List.of();
	private final JTextArea backupNote = Ui.paragraph( "", TEXT_MUTED );
	private final JPanel backupNoteRow = Ui.padded( backupNote );
	private final UiButton backupAction = new UiButton( "", ButtonKind.SECONDARY );
	private final UiButton inviteButton = new UiButton( "", ButtonKind.SECONDARY );

	// Conexion y canal en vivo (endershare-link, por el puerto del juego)
	private final JLabel networkHost = Ui.text( "" );
	private final JLabel networkAddress = Ui.text( "" );
	private final JLabel networkLocalAddress = Ui.text( "—" );
	private final JLabel networkPort = Ui.text( "" );
	private final JLabel networkNameValue = Ui.text( "" );
	private final UiButton scanButton = new UiButton( "", ButtonKind.SECONDARY );
	private final JLabel linkState = Ui.text( "" );
	private final JLabel linkPeersValue = Ui.text( "—" );
	private final JLabel linkPlayersValue = Ui.text( "—" );
	private final JTextArea linkChatArea = new JTextArea();
	private final JTextField linkChatInput = new JTextField();
	private String linkWorld;
	private boolean linkReadOnly;

	// Consola
	private final JTextArea consoleArea = new JTextArea();
	private final JTextField commandInput = new JTextField();

	// Ajustes
	private final JTextField settingsNetworkInput = new JTextField();
	private final JTextField settingsPortInput = new JTextField();
	private final JTextField settingsRamInput = new JTextField();
	private final JTextField settingsMaxPlayersInput = new JTextField();
	private final JComboBox<Integer> settingsAutoSave = new JComboBox<>();
	private final JCheckBox publicUrlCheck = new JCheckBox();
	private final JLabel publicUrlValue = Ui.caption( "" );
	private final JLabel settingsStatus = Ui.caption( "" );
	private final UiButton saveSettingsButton = new UiButton( "", ButtonKind.PRIMARY );
	private final UiButton importButton = new UiButton( "", ButtonKind.SECONDARY );
	private final JLabel settingsPathValue = Ui.text( "" );
	private String publicUrlAddress;
	private boolean publicUrlEnabled;

	// Preferencias
	private final JLabel preferencesAccount = Ui.text( "" );
	private final UiButton preferencesAccountButton = new UiButton( "", ButtonKind.SECONDARY );

	// Franja de transferencias
	private final JLabel transferProgressLabel = Ui.caption( "" );
	private final JProgressBar transferProgressBar = new JProgressBar( 0, 100 );
	private JPanel transferProgressStrip;

	private final JPanel serversList = Ui.stack( 0 );
	private List<ServerEntry> renderedServerEntries = null;

	private Page activePage = Page.SERVERS;
	private State state = State.empty( List.of() );
	private Instant serverStartedAt;
	/** Hay ediciones sin guardar: mientras este activo, ningun refresco pisa lo que la persona escribio. */
	private boolean settingsDirty;
	/** Los setText programaticos disparan el DocumentListener; esta bandera evita tomarlos por una edicion. */
	private boolean updatingSettingsFields;

	// ---- FASE 3 — Construccion y API publica --------------------------------

	public MinecraftDashboard( Actions actions )
	{
		this.actions = Objects.requireNonNull( actions, "actions" );
		modsPage     = new ModsPage( actions::rememberedVersion, this::appendActivity,
				( file, percent ) -> javax.swing.SwingUtilities.invokeLater( () -> showTransferProgress( tr( "Downloading the mod" ), "", percent, file != null ) ) );
		setLayout( new BorderLayout() );
		setBackground( APP_BACKGROUND );

		add( buildSidebar(), BorderLayout.WEST );
		add( buildWorkspace(), BorderLayout.CENTER );

		configureActions();
		configureSettingsEditor();
		configureUptimeClock();
		retranslate();
		showPage( Page.SERVERS );
	}

	/** Reescribe la interfaz entera en el idioma puesto, sin perder pagina, consola ni lo que se este editando. */
	public void retranslate()
	{
		translations.forEach( Runnable::run );
		modsPage.paint();
		renderedServerEntries = null;
		showLinkState();
		setState( state );
		showPage( activePage );
	}

	private void bind( Runnable translation )
	{
		translations.add( translation );
	}

	/** Rotulo fijo que cambia con el idioma. */
	private JLabel fixedLabel( java.util.function.Supplier<String> text )
	{
		JLabel label = Ui.text( "" );
		bind( () -> label.setText( text.get() ) );
		return label;
	}

	private UiButton fixedButton( java.util.function.Supplier<String> text, ButtonKind kind, Runnable action )
	{
		UiButton button = Ui.button( "", kind, action );
		bind( () -> button.setText( text.get() ) );
		return button;
	}

	public UiButton primaryActionButton()
	{
		return primaryAction;
	}

	public JTextArea consoleArea()
	{
		return consoleArea;
	}

	public JTextField commandInput()
	{
		return commandInput;
	}

	public JTextField settingsNetworkInput()
	{
		return settingsNetworkInput;
	}
	public JTextField settingsPortInput()
	{
		return settingsPortInput;
	}
	public JTextField settingsRamInput()
	{
		return settingsRamInput;
	}
	public JTextField settingsMaxPlayersInput()
	{
		return settingsMaxPlayersInput;
	}
	public UiButton saveSettingsButton()
	{
		return saveSettingsButton;
	}

	public State state()
	{
		return state;
	}

	public Page activePage()
	{
		return activePage;
	}

	/** Canal en vivo conectado a un mundo, o buscando si {@code world} es null. */
	public void linkStatus( String world, boolean readOnly )
	{
		linkWorld = world;
		linkReadOnly = readOnly;
		if( world == null )
		{
			linkPeersValue.setText( "—" );
			linkPlayersValue.setText( "—" );
		}
		showLinkState();
	}

	public void linkPeers( String value )
	{
		linkPeersValue.setText( value );
	}

	public void linkPlayers( String value )
	{
		linkPlayersValue.setText( value );
	}

	public void linkChatAppend( String line )
	{
		linkChatArea.append( line + "\n" );
		linkChatArea.setCaretPosition( linkChatArea.getDocument().getLength() );
	}

	private void showLinkState()
	{
		if( linkWorld == null )
			Ui.mark( linkState, Status.NONE, tr( "Not connected" ) );
		else if( linkReadOnly )
			Ui.mark( linkState, Status.WARN, tr( "Connected to {0}, read only", linkWorld ) );
		else
			Ui.mark( linkState, Status.OK, tr( "Connected to {0}", linkWorld ) );
		linkChatInput.setEnabled( linkWorld != null && !linkReadOnly );
	}

	public void setState( State next )
	{
		// Las ediciones a medias son del mundo en que se escribieron: guardarlas en
		// otro le cambiaria el puerto y la memoria a un mundo que nadie ha tocado
		if( !state.serverPath().equals( next.serverPath() ) )
			settingsDirty = false;
		state = Objects.requireNonNull( next, "state" );
		updateSidebar();
		updateHeader();
		updateOverview();
		updateServers();
		modsPage.follow( state.serverLoaded() ? java.nio.file.Path.of( state.serverPath() ) : null, worldIdle() );
		updateHealth();
		updatePeople();
		updateNetwork();
		int hidden = app.HiddenWorlds.all().size();
		hiddenWorldsRow.setVisible( hidden > 0 );
		hiddenWorldsCount.setText( Integer.toString( hidden ) );
		updateSettings();
		updateActionAvailability();
		revalidate();
		repaint();
	}

	public void showPage( Page page )
	{
		activePage = Objects.requireNonNull( page, "page" );
		pageLayout.show( pages, page.name() );
		navigationButtons.forEach( ( target, button ) -> button.setActive( target == page ) );
		updateHeader();
		updateHealth();
		if( page == Page.BACKUPS )
			actions.findCopies();
		if( page == Page.MODS )
			modsPage.reload();
		if( page == Page.CONSOLE )
			commandInput.requestFocusInWindow();
	}

	public void markServerStarted()
	{
		serverStartedAt = Instant.now();
		updateUptime();
	}

	public void markServerStopped()
	{
		serverStartedAt = null;
		updateUptime();
	}

	/**
	 * Añade una linea a la actividad. El bloque es pequeño y vive toda la sesion
	 * (horas): se queda con las ultimas para no crecer sin limite.
	 */
	public void appendActivity( String message )
	{
		if( message == null || message.isBlank() )
			return;
		hasActivity = true;
		List<String> lines = new ArrayList<>( List.of( activityArea.getText().split( "\\R" ) ) );
		if( activityIsEmpty )
			lines.clear();
		activityIsEmpty = false;
		java.util.regex.Matcher now = TIMED_LINE.matcher( message );
		// Una copia cada diez minutos llenaba la lista de renglones iguales y empujaba
		// fuera lo que de verdad habia pasado
		if( now.matches() && now.group( 2 ).equals( repeatedActivity ) && !lines.isEmpty() )
		{
			activityRepeats++;
			lines.set( lines.size() - 1, now.group( 1 ) + "  " + tr( "{0}, {1} times since {2}", repeatedActivity, activityRepeats, repeatedSince ) );
		}
		else
		{
			lines.add( message );
			repeatedActivity = now.matches() ? now.group( 2 ) : null;
			repeatedSince    = now.matches() ? now.group( 1 ) : null;
			activityRepeats  = 1;
		}
		activityArea.setText( String.join( "\n", lines.subList( Math.max( 0, lines.size() - ACTIVITY_LINES ), lines.size() ) ) );
		revalidate();
	}

	/**
	 * Refleja la direccion publica de playit. La casilla solo se refresca sin
	 * ediciones pendientes: si no, un refresco de fondo desmarcaria lo que la
	 * persona acaba de marcar y aun no ha guardado.
	 */
	public void showPublicUrl( boolean enabled, String address )
	{
		publicUrlEnabled = enabled;
		publicUrlAddress = address == null || address.isBlank() ? null : address;
		if( !settingsDirty )
			quietly( () -> publicUrlCheck.setSelected( enabled ) );
		updatePublicUrl();
	}

	// Tres situaciones que no se pueden confundir: apagada, encendida pero todavia
	// sin direccion, y encendida con una direccion que ya se puede usar
	private void updatePublicUrl()
	{
		if( !publicUrlEnabled )
			publicUrlValue.setText( tr( "Friends join with plain Minecraft: no VPN, no Endershare." ) );
		else if( publicUrlAddress != null )
			publicUrlValue.setText( publicUrlAddress );
		else
			publicUrlValue.setText( tr( "Waiting for playit.gg: approve it in the browser or start the world." ) );
	}

	/** Por donde entra quien esta en la misma casa o VPN: la publica no les sirve si el router esta cerrado. */
	public void showLocalAddress( String address )
	{
		networkLocalAddress.setText( valueOr( address, "—" ) );
	}

	public void showAutoSave( int seconds )
	{
		if( !settingsDirty )
			quietly( () -> settingsAutoSave.setSelectedItem( seconds ) );
	}

	public void showSettingsResult( boolean success, String message )
	{
		Ui.mark( settingsStatus, success ? Status.OK : Status.BAD, message );
		if( success )
		{
			settingsDirty = false;
			saveSettingsButton.setEnabled( false );
		}
	}

	/** {@code percent} negativo = aun no se sabe el total. Solo desde el hilo de la interfaz. */
	public void showTransferProgress( String title, String detail, int percent, boolean active )
	{
		transferProgressStrip.setVisible( active );
		if( !active )
			return;
		String text = detail == null || detail.isBlank() ? title : title + ": " + detail;
		transferProgressLabel.setText( percent >= 0 ? text + ", " + percent + " %" : text );
		transferProgressBar.setIndeterminate( percent < 0 );
		if( percent >= 0 )
			transferProgressBar.setValue( percent );
	}

	// ---- FASE 4 — Marco: menu y cabecera ------------------------------------

	private JPanel buildSidebar()
	{
		JPanel sidebar = new JPanel( new BorderLayout() );
		sidebar.setBackground( SIDEBAR_BACKGROUND );
		sidebar.setPreferredSize( new Dimension( 240, 0 ) );
		sidebar.setBorder( BorderFactory.createMatteBorder( 0, 0, 0, 1, HAIRLINE ) );

		JLabel name = DashboardTheme.label( "Endershare", TEXT, BODY, Font.BOLD );
		name.setIcon( new AccentSquare() );
		name.setIconTextGap( 9 );
		// La version va siempre a la vista: los avisos de fallos llegan con captura
		// y sin ella no se sabe contra que version se esta mirando
		JLabel version = Ui.caption( app.UpdateChecker.currentVersion() );
		JPanel brand = Ui.columns( 8, new double[]{ -1, 0 }, name, version );
		brand.setBorder( BorderFactory.createCompoundBorder( Ui.bottomLine(), BorderFactory.createEmptyBorder( 22, 16, 18, 16 ) ) );
		sidebar.add( brand, BorderLayout.NORTH );

		JPanel navigation = Ui.stack( 0, navigationButtonFor( Page.SERVERS ), serverNavHeader );
		serverNavHeader.setBorder( BorderFactory.createEmptyBorder( 20, 16, 8, 16 ) );
		SERVER_PAGES.forEach( page -> navigation.add( navigationButtonFor( page ) ) );
		navigation.setBorder( BorderFactory.createEmptyBorder( 10, 0, 10, 0 ) );
		sidebar.add( navigation, BorderLayout.CENTER );

		JPanel account = Ui.columns( 8, new double[]{ -1, 0 }, accountName, accountButton );
		account.setBorder( BorderFactory.createCompoundBorder( BorderFactory.createMatteBorder( 1, 0, 0, 0, HAIRLINE ),
				BorderFactory.createEmptyBorder( 8, 16, 8, 4 ) ) );
		JPanel bottom = Ui.stack( 10, navigationButtonFor( Page.PREFERENCES ), account );
		sidebar.add( bottom, BorderLayout.SOUTH );
		return sidebar;
	}

	private NavItem navigationButtonFor( Page page )
	{
		NavItem button = new NavItem( page.icon(), "" );
		button.addActionListener( event -> showPage( page ) );
		bind( () -> button.setText( page.title() ) );
		navigationButtons.put( page, button );
		return button;
	}

	private JPanel buildWorkspace()
	{
		JPanel workspace = new JPanel( new BorderLayout() );
		workspace.setBackground( APP_BACKGROUND );
		workspace.add( buildHeader(), BorderLayout.NORTH );
		workspace.add( buildProgressStrip(), BorderLayout.SOUTH );

		pages.setBackground( APP_BACKGROUND );
		pages.add( wrapPage( buildServersPage() ), Page.SERVERS.name() );
		pages.add( wrapPage( buildOverviewPage() ), Page.OVERVIEW.name() );
		pages.add( wrapPage( page( modsPage ) ), Page.MODS.name() );
		pages.add( wrapPage( buildBackupsPage() ), Page.BACKUPS.name() );
		pages.add( wrapPage( buildNetworkPage() ), Page.NETWORK.name() );
		pages.add( buildConsolePage(), Page.CONSOLE.name() );
		pages.add( wrapPage( buildSettingsPage() ), Page.SETTINGS.name() );
		pages.add( wrapPage( buildPreferencesPage() ), Page.PREFERENCES.name() );
		workspace.add( pages, BorderLayout.CENTER );
		return workspace;
	}

	/** Cabecera unica: de donde vienes, titulo con su estado, una frase y las acciones a la derecha. */
	private JPanel buildHeader()
	{
		breadcrumb.setCursor( Cursor.getPredefinedCursor( Cursor.HAND_CURSOR ) );
		breadcrumb.addMouseListener( new MouseAdapter()
		{
			@Override
			public void mouseClicked( MouseEvent event )
			{
				showPage( Page.SERVERS );
			}
		} );

		worldsActions = Ui.trailing(
				fixedButton( () -> tr( "Open folder" ), ButtonKind.SECONDARY, actions::openServer ),
				fixedButton( () -> tr( "New world" ), ButtonKind.PRIMARY, actions::createServer ),
				Ui.menu( tr( "More actions" ), menu -> menu.add( Ui.item( tr( "Check again now" ), actions::refreshNetwork ) ) ) );
		playAction.addActionListener( event -> openedEntry().ifPresent( actions::playWorld ) );
		bind( () -> playAction.setText( state.phase() == Phase.REMOTE_HOST ? tr( "Go in" ) : tr( "Play" ) ) );
		serverActions = Ui.trailing( playAction, primaryAction, Ui.menu( tr( "More actions" ), this::fillServerMenu ) );

		JPanel heading = Ui.columns( 14, new double[]{ 0, -1, 0, 0 }, pageTitle, phaseMark, worldsActions, serverActions );

		JPanel message = Ui.columns( 16, new double[]{ -1, 0 }, errorText, errorRetry );
		errorBanner = Ui.stack( 0, message );
		errorBanner.setOpaque( true );
		errorBanner.setBackground( STOP_TINT );
		errorBanner.setBorder( BorderFactory.createCompoundBorder( BorderFactory.createLineBorder( DashboardTheme.BORDER ),
				BorderFactory.createEmptyBorder( 8, 15, 8, 8 ) ) );

		JPanel header = Ui.stack( 6, breadcrumb, heading, pageNote, errorBanner, healthBanner );
		header.setBorder( BorderFactory.createEmptyBorder( 24, Ui.PAGE_PAD, 18, Ui.PAGE_PAD ) );
		return header;
	}

	private void fillServerMenu( JPopupMenu menu )
	{
		boolean idle = worldIdle();
		menu.add( Ui.item( tr( "Check who has it open" ), actions::refreshNetwork ) ).setEnabled( !state.phase().isBusy() );
		menu.add( Ui.item( tr( "Download the latest copy" ), actions::syncNow ) ).setEnabled( canPull() );
		menu.add( Ui.item( tr( "Import a world" ), actions::importWorld ) ).setEnabled( idle );
		menu.addSeparator();
		menu.add( Ui.item( tr( "Open the mods folder" ), actions::openModsFolder ) );
		menu.add( Ui.item( tr( "Open the world folder" ), actions::openServerFolder ) );
		menu.addSeparator();
		menu.add( Ui.item( tr( "How friends join" ), this::showJoinHelp ) );
	}

	private void showJoinHelp()
	{
		FormWindow help = new FormWindow( tr( "How friends join" ), null, null );
		help.body( Ui.stack( 12,
				Ui.paragraph( tr( "With a public address: turn it on in Settings, copy the address and paste it in Minecraft. Nothing else to install." ), TEXT ),
				Ui.paragraph( tr( "With a VPN: everyone joins the same Tailscale, Hamachi or Radmin network and uses the same network name in Settings." ), TEXT ),
				Ui.paragraph( tr( "If nobody can join: allow Java and port {0} through the firewall.", state.port() ), TEXT ) ) );
		help.open();
	}

	/**
	 * Franja de progreso abajo a la derecha, como un editor: mientras se descarga
	 * o se copia un mundo, dice que se esta esperando y cuanto queda.
	 */
	private JPanel buildProgressStrip()
	{
		transferProgressBar.setPreferredSize( new Dimension( 180, 4 ) );
		transferProgressBar.setBorderPainted( false );
		JPanel strip = Ui.columns( 14, new double[]{ -1, 180 }, transferProgressLabel, transferProgressBar );
		transferProgressLabel.setHorizontalAlignment( JLabel.RIGHT );
		strip.setBorder( BorderFactory.createCompoundBorder( BorderFactory.createMatteBorder( 1, 0, 0, 0, HAIRLINE ),
				BorderFactory.createEmptyBorder( 9, Ui.PAGE_PAD, 9, Ui.PAGE_PAD ) ) );
		strip.setVisible( false );
		transferProgressStrip = strip;
		return strip;
	}

	// ---- FASE 5 — Paginas ---------------------------------------------------

	private JPanel buildServersPage()
	{
		return page( serversList );
	}

	private JPanel buildOverviewPage()
	{
		JPanel figures = new JPanel( new view.components.Layouts.Columns( 0, true, -1, -1, -1, -1 ) );
		figures.setOpaque( false );
		for( Figure figure : List.of( playersFigure, uptimeFigure, ramFigure, backupFigure ) )
			figures.add( figure );
		figures.setBorder( BorderFactory.createMatteBorder( 1, 1, 1, 0, HAIRLINE ) );

		overviewCopy.addActionListener( event -> copyAddress( overviewCopy ) );
		bind( () -> overviewCopy.setText( tr( "Copy" ) ) );
		JPanel address = Ui.block( fixedLabel( () -> tr( "Address to join" ) ), overviewCopy, Ui.padded( overviewAddress ) );

		JPanel players = Ui.block( fixedLabel( () -> tr( "Players" ) ), null, Ui.padded( connectedPlayersArea ) );
		JPanel activity = Ui.block( fixedLabel( () -> tr( "Activity" ) ), null, Ui.padded( activityArea ) );
		JPanel lower = new JPanel( new view.components.Layouts.Columns( Ui.GAP, true, -1, -2 ) );
		lower.setOpaque( false );
		lower.add( players );
		lower.add( activity );
		return page( figures, address, lower );
	}

	private JPanel buildBackupsPage()
	{
		backupNextRow = Ui.row( fixedLabel( () -> tr( "Next copy" ) ), backupNext );
		JPanel copy = Ui.block( fixedLabel( () -> tr( "Copy on GitHub" ) ), backupAction,
				Ui.row( fixedLabel( () -> tr( "State" ) ), backupState ),
				Ui.row( fixedLabel( () -> tr( "Last copy" ) ), backupLast ), backupNextRow,
				Ui.row( fixedLabel( () -> tr( "Account" ) ), backupAccount ),
				Ui.row( fixedLabel( () -> tr( "Repository" ) ), backupRepository ),
				backupNoteRow );

		inviteButton.addActionListener( event -> actions.inviteHost() );
		bind( () -> inviteButton.setText( tr( "Invite" ) ) );
		bind( this::updatePeople );
		JPanel shared = Ui.block( fixedLabel( () -> tr( "Who can open it" ) ), inviteButton, Ui.padded( peopleNote ) );
		copiesRetry.addActionListener( event -> actions.findCopies() );
		bind( () -> copiesRetry.setText( tr( "Retry now" ) ) );
		JPanel earlier = Ui.block( fixedLabel( () -> tr( "Earlier copies" ) ), copiesRetry, copiesList );
		return page( copy, shared, earlier );
	}

	/** @param problem por que no hay lista, o vacio */
	public void showCopies( List<WorldCopies.Copy> found, String problem )
	{
		copies = found;
		if( found != null )
		{
			// La mas nueva es el mundo de ahora: volver a ella no cambiaria nada. Lo que quedo
			// aparte no es el de ahora, aunque sea lo ultimo que se subio
			List<WorldCopies.Copy> earlier = new java.util.ArrayList<>( found );
			found.stream().filter( copy -> copy.origin() != WorldCopies.Origin.ASIDE ).findFirst().ifPresent( earlier::remove );
			copies = List.copyOf( earlier );
		}
		copiesProblem = problem;
		updateCopies();
	}

	/** Una copia por renglon y volver a ella; con el mundo en marcha se ven, pero no se tocan. */
	private void updateCopies()
	{
		List<Object> next = java.util.Arrays.asList( copies, copiesProblem, worldIdle(), state.githubAuthenticated(), UiSettings.language() );
		if( next.equals( renderedCopies ) )
			return;
		renderedCopies = next;
		copiesList.removeAll();
		// Sin conexion, el «reintentar» de arriba vale para las dos cosas
		copiesRetry.setVisible( !copiesProblem.isBlank() && !"OFFLINE".equals( state.syncState() ) );
		if( !state.githubAuthenticated() )
			copiesList.add( Ui.padded( Ui.paragraph( tr( "Sign in to GitHub to see them." ), TEXT_MUTED ) ) );
		else if( copies == null )
			for( int row = 0; row < 3; row++ )
				copiesList.add( greyRow() );
		else if( copies.isEmpty() )
			copiesList.add( Ui.padded( Ui.paragraph( !copiesProblem.isBlank() ? copiesProblem : tr( "There are none yet." ), TEXT_MUTED ) ) );
		else
		{
			if( !worldIdle() )
			{
				JPanel hint = Ui.padded( Ui.paragraph( tr( "The world has to be stopped to go back to one of these." ), TEXT_MUTED ) );
				hint.setBorder( BorderFactory.createCompoundBorder( Ui.bottomLine(), hint.getBorder() ) );
				copiesList.add( hint );
			}
			copies.forEach( copy -> copiesList.add( copyRow( copy ) ) );
		}
		copiesList.revalidate();
		copiesList.repaint();
	}

	/** La lista llega en unos segundos: mientras, el hueco tiene su forma. */
	private static JPanel greyRow()
	{
		JPanel bar = new JPanel();
		bar.setBackground( HOVER_BACKGROUND );
		bar.setPreferredSize( new Dimension( 150, 14 ) );
		JPanel row = Ui.columns( 16, new double[]{ 150, -1 }, bar, Ui.stack( 0 ) );
		row.setBorder( BorderFactory.createCompoundBorder( Ui.bottomLine(), BorderFactory.createEmptyBorder( 16, 16, 17, 16 ) ) );
		return row;
	}

	private JPanel copyRow( WorldCopies.Copy copy )
	{
		JPanel noButton = Ui.stack( 0 );
		noButton.setPreferredSize( new Dimension( 0, 32 ) );
		Component back = worldIdle() ? Ui.button( tr( "Go back" ), ButtonKind.LINK, () -> actions.goBackTo( copy ) ) : noButton;
		// El nombre solo dice algo cuando la subio otro
		String who = copy.who().equalsIgnoreCase( state.githubAccount() ) ? "" : copy.who();
		if( copy.origin() == WorldCopies.Origin.ASIDE )
			who = tr( "{0}, from another computer", copy.who() );
		else if( copy.origin() == WorldCopies.Origin.RETURN )
			who = tr( "Return to an earlier one" );
		JPanel row = Ui.columns( 16, new double[]{ 190, -1, 0 }, Ui.text( When.exactly( copy.at() ) ), Ui.dim( who ), back );
		row.setBorder( BorderFactory.createCompoundBorder( Ui.bottomLine(), BorderFactory.createEmptyBorder( 8, 16, 7, 12 ) ) );
		return row;
	}

	/** Quien puede abrir el mundo segun GitHub; con uno solo sigue la explicacion de para que sirve invitar. */
	public void showPeople( List<String> names )
	{
		people = List.copyOf( names );
		updatePeople();
	}

	private void updatePeople()
	{
		boolean shared = people.size() > 1;
		// Sin respuesta la lista viene vacia, y «no hay nadie» seria inventarselo
		boolean unknown = people.isEmpty() && state.repositoryLinked();
		peopleNote.setText( unknown ? tr( "GitHub has not said yet." ) : shared
				? people.stream().map( name -> name.equalsIgnoreCase( state.githubAccount() ) ? tr( "{0}, you", name ) : name )
						.collect( java.util.stream.Collectors.joining( "\n" ) )
				: tr( "Whoever you invite can open this world on their computer and carry on where you left it." ) );
		peopleNote.setForeground( shared ? TEXT : TEXT_MUTED );
	}

	private JPanel buildNetworkPage()
	{
		scanButton.addActionListener( event -> actions.refreshNetwork() );
		bind( () -> scanButton.setText( tr( "Check now" ) ) );
		networkAddress.setFont( DashboardTheme.mono( BODY ) );
		networkLocalAddress.setFont( DashboardTheme.mono( BODY ) );
		vpnAddressRow = Ui.row( fixedLabel( () -> tr( "On your network or VPN" ) ), networkLocalAddress );
		vpnNameRow    = Ui.row( fixedLabel( () -> tr( "Network name" ) ), networkNameValue );
		JPanel connection = Ui.block( fixedLabel( () -> tr( "Who has it open" ) ), scanButton,
				Ui.row( fixedLabel( () -> tr( "Host" ) ), networkHost ),
				Ui.row( fixedLabel( () -> tr( "Address" ) ), networkAddress ),
				Ui.row( fixedLabel( () -> tr( "Port" ) ), networkPort ), vpnAddressRow, vpnNameRow );

		configureLog( linkChatArea );
		JScrollPane chat = Ui.scroll( linkChatArea, PANEL_BACKGROUND );
		chat.setPreferredSize( new Dimension( 100, 170 ) );
		bind( () -> linkChatInput.putClientProperty( "JTextField.placeholderText", tr( "Write to everyone in the world" ) ) );
		JPanel live = Ui.block( fixedLabel( () -> tr( "World chat" ) ), null,
				Ui.row( fixedLabel( () -> tr( "Channel" ) ), linkState ),
				Ui.row( fixedLabel( () -> tr( "With Endershare open" ) ), linkPeersValue ),
				Ui.row( fixedLabel( () -> tr( "In the game" ) ), linkPlayersValue ),
				chat, inputLine( linkChatInput ) );
		return page( connection, live );
	}

	private JPanel buildConsolePage()
	{
		configureLog( consoleArea );
		bind( () -> commandInput.putClientProperty( "JTextField.placeholderText", tr( "Minecraft command, for example: list" ) ) );
		commandInput.setFont( DashboardTheme.mono( BODY ) );

		JPanel terminal = new JPanel( new BorderLayout() );
		terminal.setBackground( PANEL_BACKGROUND );
		terminal.setBorder( DashboardTheme.sectionBorder() );
		terminal.add( Ui.scroll( consoleArea, PANEL_BACKGROUND ), BorderLayout.CENTER );
		terminal.add( inputLine( commandInput ), BorderLayout.SOUTH );

		JPanel page = new JPanel( new BorderLayout() );
		page.setBackground( APP_BACKGROUND );
		page.setBorder( BorderFactory.createEmptyBorder( 0, Ui.PAGE_PAD, Ui.PAGE_PAD, Ui.PAGE_PAD ) );
		page.add( terminal, BorderLayout.CENTER );
		return page;
	}

	private static JPanel inputLine( JTextField input )
	{
		JPanel line = Ui.stack( 0, input );
		line.setBorder( BorderFactory.createCompoundBorder( BorderFactory.createMatteBorder( 1, 0, 0, 0, HAIRLINE ),
				BorderFactory.createEmptyBorder( 10, 12, 10, 12 ) ) );
		return line;
	}

	private JPanel buildSettingsPage()
	{
		for( int seconds : AUTOSAVE_SECONDS )
			settingsAutoSave.addItem( seconds );
		describeItems( settingsAutoSave, MinecraftDashboard::autoSaveWord );

		JPanel first = Ui.columns( 20, new double[]{ -1, -1 },
				editorField( () -> tr( "Port" ), settingsPortInput, () -> tr( "From 1 to 65535" ) ),
				editorField( () -> tr( "Memory" ), settingsRamInput, () -> tr( "For example 4G or 2048M" ) ) );
		JPanel second = Ui.columns( 20, new double[]{ -1, -1 },
				editorField( () -> tr( "Most players at once" ), settingsMaxPlayersInput, () -> tr( "From 1 to 1000" ) ),
				editorField( () -> tr( "Copy while playing" ), settingsAutoSave, () -> tr( "Saves the world to GitHub without stopping it" ) ) );
		JPanel third = Ui.columns( 20, new double[]{ -1, -1 },
				editorField( () -> tr( "Network name" ), settingsNetworkInput, () -> tr( "The same for everyone who plays over VPN" ) ),
				Ui.stack( 0 ) );

		publicUrlCheck.setOpaque( false );
		publicUrlCheck.setFont( DashboardTheme.font( Font.PLAIN, BODY ) );
		bind( () -> publicUrlCheck.setText( tr( "Public address with playit.gg" ) ) );
		JPanel publicUrl = Ui.stack( 4, publicUrlCheck, publicUrlValue );

		bind( () -> saveSettingsButton.setText( tr( "Save" ) ) );
		JPanel save = Ui.columns( 12, new double[]{ -1, 0 }, settingsStatus, saveSettingsButton );
		JPanel form = Ui.stack( 18, first, second, third, publicUrl, save );
		form.setBorder( BorderFactory.createEmptyBorder( 18, 16, 16, 16 ) );
		JPanel editor = Ui.block( fixedLabel( () -> tr( "How it starts on this computer" ) ), null, form );

		bind( () -> importButton.setText( tr( "Import" ) ) );
		importButton.addActionListener( event -> actions.importWorld() );
		JPanel files = Ui.block( fixedLabel( () -> tr( "World files" ) ), null,
				actionLine( () -> tr( "Folder" ), settingsPathValue,
						fixedButton( () -> tr( "Open" ), ButtonKind.SECONDARY, actions::openServerFolder ) ),
				actionLine( () -> tr( "Operators" ), fixedLabel( () -> tr( "Who can use server commands" ) ),
						fixedButton( () -> tr( "Change" ), ButtonKind.SECONDARY, actions::editOperators ) ),
				actionLine( () -> tr( "Another world" ), fixedLabel( () -> tr( "Replaces this one, which is kept aside" ) ), importButton ) );
		return page( editor, files );
	}

	private JPanel buildPreferencesPage()
	{
		JComboBox<UiSettings.Language> language = new JComboBox<>( UiSettings.Language.values() );
		describeItems( language, value -> value == UiSettings.Language.SPANISH ? "Español" : "English" );
		language.setSelectedItem( UiSettings.language() );
		language.addActionListener( event ->
		{
			UiSettings.Language chosen = (UiSettings.Language) language.getSelectedItem();
			if( chosen != UiSettings.language() )
				actions.changeLanguage( chosen );
		} );

		JComboBox<UiSettings.Theme> theme = new JComboBox<>( UiSettings.Theme.values() );
		describeItems( theme, value -> switch( value )
		{
			case SYSTEM -> tr( "Same as the computer" );
			case LIGHT -> tr( "Light" );
			case DARK -> tr( "Dark" );
		} );
		theme.setSelectedItem( UiSettings.theme() );
		theme.addActionListener( event -> actions.changeTheme( (UiSettings.Theme) theme.getSelectedItem() ) );
		bind( theme::repaint );

		// El ajuste vive en Notifier (guardado en el data dir): la casilla habla con el
		JCheckBox notifications = new JCheckBox();
		notifications.setOpaque( false );
		notifications.setFont( DashboardTheme.font( Font.PLAIN, BODY ) );
		notifications.setSelected( app.Notifier.isEnabled() );
		notifications.addActionListener( event -> app.Notifier.setEnabled( notifications.isSelected() ) );
		bind( () -> notifications.setText( tr( "When someone opens or frees one of my worlds" ) ) );
		JLabel always = Ui.caption( "" );
		bind( () -> always.setText( tr( "If your world stops being saved, you are always told." ) ) );

		UiButton showHidden = fixedButton( () -> tr( "Show them" ), ButtonKind.SECONDARY, actions::showHiddenWorlds );
		hiddenWorldsRow     = Ui.row( fixedLabel( () -> tr( "Hidden worlds" ) ), Ui.columns( 12, new double[]{ -1, 0 }, hiddenWorldsCount, showHidden ) );
		JPanel look = Ui.block( fixedLabel( () -> tr( "This computer" ) ), null,
				Ui.row( fixedLabel( () -> tr( "Language" ) ), leading( language ) ),
				Ui.row( fixedLabel( () -> tr( "Colours" ) ), leading( theme ) ),
				Ui.row( fixedLabel( () -> tr( "Tell me" ) ), Ui.stack( 4, notifications, always ) ), hiddenWorldsRow );

		preferencesAccountButton.addActionListener( event -> toggleSession() );
		JPanel account = Ui.block( new JLabel( "GitHub" ), preferencesAccountButton,
				Ui.row( fixedLabel( () -> tr( "Account" ) ), preferencesAccount ) );

		// El informe junta version, estado y actividad en el portapapeles: es lo que
		// se pega en un chat cuando algo falla, sin buscar ficheros a mano
		UiButton report = fixedButton( () -> tr( "Copy report" ), ButtonKind.SECONDARY, () ->
		{
		} );
		report.addActionListener( event ->
		{
			copyToClipboard( diagnosticsReport() );
			confirmCopied( report, () -> tr( "Copy report" ) );
		} );
		JPanel about = Ui.block( new JLabel( "Endershare" ), report,
				Ui.row( fixedLabel( () -> tr( "Version" ) ), Ui.text( app.UpdateChecker.currentVersion() ) ),
				Ui.row( fixedLabel( () -> tr( "New versions" ) ), updatesState ) );
		bind( this::updateNewVersions );
		return page( look, account, about );
	}

	private JPanel editorField( java.util.function.Supplier<String> title, JComponent input, java.util.function.Supplier<String> helper )
	{
		JLabel label = Ui.caption( "" );
		JLabel hint = Ui.caption( "" );
		label.setForeground( TEXT );
		bind( () -> label.setText( title.get() ) );
		bind( () -> hint.setText( helper.get() ) );
		return Ui.stack( 6, label, input, hint );
	}

	private JPanel actionLine( java.util.function.Supplier<String> label, JLabel value, UiButton button )
	{
		JLabel name = fixedLabel( label );
		name.setForeground( TEXT_MUTED );
		JPanel line = Ui.columns( 16, new double[]{ 190, -1, 0 }, name, value, button );
		line.setBorder( BorderFactory.createCompoundBorder( Ui.bottomLine(), BorderFactory.createEmptyBorder( 7, 16, 7, 10 ) ) );
		return line;
	}

	private static JPanel leading( JComponent input )
	{
		return Ui.columns( 0, new double[]{ 240, -1 }, input, Ui.stack( 0 ) );
	}

	/** Lo que se lee de cada opcion: el desplegable guarda el valor y no su texto, que cambia de idioma. */
	private static <T> void describeItems( JComboBox<T> combo, java.util.function.Function<T, String> words )
	{
		combo.setRenderer( new DefaultListCellRenderer()
		{
			@SuppressWarnings( "unchecked" )
			@Override
			public Component getListCellRendererComponent( JList<?> list, Object value, int index, boolean selected, boolean focused )
			{
				return super.getListCellRendererComponent( list, value == null ? "" : words.apply( (T) value ), index, selected, focused );
			}
		} );
	}

	private static String autoSaveWord( int seconds )
	{
		if( seconds == 0 )
			return tr( "Never" );
		if( seconds < 60 * 60 )
			return tr( "Every {0} min", seconds / 60 );
		return seconds == 60 * 60 ? tr( "Every hour" ) : tr( "Every {0} hours", seconds / 3600 );
	}

	// ---- FASE 6 — Escuchas, edicion de ajustes y reloj ----------------------

	private void configureActions()
	{
		primaryAction.addActionListener( event -> actions.toggleServer() );
		errorRetry.addActionListener( event -> actions.createRepository() );
		bind( () -> errorRetry.setText( tr( "Retry the copy" ) ) );
		accountButton.addActionListener( event -> toggleSession() );
		backupAction.addActionListener( event -> runBackupAction() );
		commandInput.addActionListener( event ->
		{
			String command = commandInput.getText().trim();
			if( !command.isBlank() )
				actions.sendCommand( command );
			commandInput.setText( "" );
		} );
		linkChatInput.addActionListener( event ->
		{
			String message = linkChatInput.getText().trim();
			if( !message.isBlank() )
				actions.sendLinkChat( message );
			linkChatInput.setText( "" );
		} );
	}

	private void toggleSession()
	{
		if( !state.githubAuthenticated() )
		{
			actions.signIntoGitHub();
			return;
		}
		// Salir deja el mundo sin copias: se pregunta, que el boton esta siempre a mano
		if( Dialogs.confirm( tr( "Sign out of GitHub?" ),
				tr( "Your worlds stay on this computer, but they are not copied until you sign in again." ), tr( "Sign out" ) ) )
			actions.signOutOfGitHub();
	}

	private void runBackupAction()
	{
		if( !state.githubAuthenticated() )
			actions.signIntoGitHub();
		else if( state.phase() == Phase.ONLINE && state.repositoryLinked() )
			actions.copyNow();
		else if( !state.repositoryLinked() || state.backupFailed() )
			actions.createRepository();
		else
			actions.syncNow();
	}

	private void configureSettingsEditor()
	{
		DocumentListener dirtyListener = new DocumentListener()
		{
			@Override
			public void insertUpdate( DocumentEvent event )
			{
				markSettingsEdited();
			}
			@Override
			public void removeUpdate( DocumentEvent event )
			{
				markSettingsEdited();
			}
			@Override
			public void changedUpdate( DocumentEvent event )
			{
				markSettingsEdited();
			}
		};
		for( JTextField field : settingsFields() )
			field.getDocument().addDocumentListener( dirtyListener );
		settingsAutoSave.addActionListener( event -> markSettingsEdited() );
		publicUrlCheck.addItemListener( event -> markSettingsEdited() );
		saveSettingsButton.addActionListener( event -> submitSettings() );
	}

	private List<JTextField> settingsFields()
	{
		return List.of( settingsNetworkInput, settingsPortInput, settingsRamInput, settingsMaxPlayersInput );
	}

	private void markSettingsEdited()
	{
		if( updatingSettingsFields )
			return;
		settingsDirty = true;
		updateSettingsStatus();
		saveSettingsButton.setEnabled( worldIdle() );
	}

	private void quietly( Runnable change )
	{
		updatingSettingsFields = true;
		try
		{
			change.run();
		}
		finally
		{
			updatingSettingsFields = false;
		}
	}

	/**
	 * Valida el formulario entero antes de tocar nada. Las validaciones lanzan
	 * IllegalArgumentException con el mensaje ya redactado para la persona: asi
	 * ningun valor a medias llega al controlador si el siguiente campo falla.
	 */
	private void submitSettings()
	{
		try
		{
			String network = settingsNetworkInput.getText().trim();
			if( network.isBlank() )
				throw new IllegalArgumentException( tr( "Write a network name." ) );
			int port = parseRange( settingsPortInput.getText(), tr( "Port" ), 1, 65_535 );
			String ram = settingsRamInput.getText().trim().toUpperCase( Locale.ROOT );
			if( !ram.matches( "[1-9][0-9]*[GM]" ) )
				throw new IllegalArgumentException( tr( "Write the memory like 4G or 2048M." ) );
			int maxPlayers = parseRange( settingsMaxPlayersInput.getText(), tr( "Most players at once" ), 1, 1_000 );
			int autoSave = settingsAutoSave.getSelectedItem() instanceof Integer seconds ? seconds : AUTOSAVE_SECONDS[2];
			actions.saveServerSettings( new SettingsDraft( network, port, ram, maxPlayers, autoSave, publicUrlCheck.isSelected() ) );
		}
		catch( IllegalArgumentException invalid )
		{
			showSettingsResult( false, invalid.getMessage() );
		}
	}

	private static int parseRange( String value, String label, int minimum, int maximum )
	{
		try
		{
			int parsed = Integer.parseInt( value.trim() );
			if( parsed < minimum || parsed > maximum )
				throw new NumberFormatException();
			return parsed;
		}
		catch( NumberFormatException invalid )
		{
			throw new IllegalArgumentException( tr( "{0}: write a number from {1} to {2}.", label, minimum, maximum ) );
		}
	}

	/** Un Timer de Swing ya dispara en el hilo de la interfaz: puede tocar la etiqueta directamente. */
	private void configureUptimeClock()
	{
		Timer timer = new Timer( 10_000, event ->
		{
			updateUptime();
			updateNewVersions();
			// Los avisos dicen cuanto hace y cuanto falta: envejecen aunque no pase nada
			updateHealth();
		} );
		timer.setRepeats( true );
		timer.start();
	}

	private void updateUptime()
	{
		String value = serverStartedAt == null ? "—" : When.lasting( Duration.between( serverStartedAt, Instant.now() ) );
		uptimeFigure.show( tr( "Time running" ), value, "", null );
	}

	// ---- FASE 7 — Refresco de la vista a partir del State -------------------

	private void updateSidebar()
	{
		boolean signedIn = state.githubAuthenticated();
		accountName.setText( signedIn ? state.githubAccount() : tr( "Without GitHub" ) );
		accountName.setForeground( signedIn ? TEXT : TEXT_MUTED );
		accountButton.setText( signedIn ? tr( "Sign out" ) : tr( "Sign in" ) );
		preferencesAccount.setText( signedIn ? state.githubAccount() : tr( "Not signed in" ) );
		preferencesAccountButton.setText( signedIn ? tr( "Sign out" ) : tr( "Sign in" ) );

		// Las paginas del mundo aparecen al entrar en uno y llevan su nombre encima;
		// sin mundo abierto solo estan la lista y las preferencias
		boolean loaded = state.serverLoaded();
		serverNavHeader.setText( loaded ? state.serverName() : "" );
		serverNavHeader.setToolTipText( loaded ? state.serverPath() : null );
		serverNavHeader.setVisible( loaded );
		for( Page page : SERVER_PAGES )
			navigationButtons.get( page ).setVisible( loaded );
		if( !loaded && SERVER_PAGES.contains( activePage ) )
			showPage( Page.SERVERS );
	}

	private void updateHeader()
	{
		boolean serverPage = SERVER_PAGES.contains( activePage );
		breadcrumb.setVisible( serverPage );
		breadcrumb.setText( activePage == Page.OVERVIEW ? tr( "Worlds" ) : tr( "Worlds" ) + "  /  " + state.serverName() );
		pageTitle.setText( activePage == Page.OVERVIEW ? state.serverName() : activePage.title() );
		// Fuera de un mundo se vacia y no se esconde: es quien empuja los botones a la derecha
		// «En marcha» en verde y «ya se puede entrar» no valen mientras se pierde lo jugado
		boolean losing = serverPage && state.phase() == Phase.ONLINE && health.isSerious();
		if( losing )
			Ui.mark( phaseMark, Phase.ERROR.status(), Phase.ERROR.label() );
		else if( serverPage )
			Ui.mark( phaseMark, state.phase().status(), state.phase().label() );
		else
		{
			phaseMark.setIcon( null );
			phaseMark.setText( "" );
		}
		// Sin mundos, la guia de abajo ya tiene esos mismos botones
		worldsActions.setVisible( activePage == Page.SERVERS && !state.recentServers().isEmpty() );
		serverActions.setVisible( serverPage );

		String note = "";
		if( activePage == Page.SERVERS )
			note = worldsSummary();
		// La frase del estado va en el Resumen; en las demas solo mientras algo se mueve
		// «Ya se puede entrar» encima de «desde fuera no puede entrar nadie» no lo entiende nadie
		else if( serverPage && !losing && !health.has( app.WorldHealth.Kind.NOT_REACHABLE ) && state.phase() != Phase.ERROR && (activePage == Page.OVERVIEW || state.phase().isBusy()) )
			note = state.phaseDetail();
		pageNote.setText( note );
		pageNote.setVisible( !note.isBlank() );

		errorText.setText( state.errorMessage() );
		errorBanner.setVisible( serverPage && !state.errorMessage().isBlank() );
		errorRetry.setVisible( state.githubAuthenticated() && state.backupFailed() );

		// Con el mundo ocupado el boton dice lo que esta pasando en vez de ofrecer
		// una accion: no se puede pulsar a mitad de un arranque
		boolean online = state.phase() == Phase.ONLINE;
		if( online )
			primaryAction.setText( tr( "Stop world" ) );
		else if( state.phase().isBusy() )
			primaryAction.setText( state.phase().label() );
		else
			primaryAction.setText( tr( "Start world" ) );
		primaryAction.setKind( online ? ButtonKind.DANGER : ButtonKind.SECONDARY );
		playAction.setKind( losing ? ButtonKind.SECONDARY : ButtonKind.PRIMARY );
	}

	private java.util.Optional<ServerEntry> openedEntry()
	{
		return state.recentServers().stream().filter( ServerEntry::selected ).findFirst();
	}

	/** Se puede jugar si ya esta abierto en algun sitio o si se puede arrancar aqui. */
	private static boolean playable( ServerEntry entry )
	{
		// Sin saber si lo tiene otro no se arranca: el arranque lo negaria de todos modos
		if( entry.world() != null && !entry.world().known() )
			return false;
		boolean live = entry.world() != null && entry.world().live();
		return live ? entry.world().mine() || entry.world().joinable() : entry.kind() == Kind.LOCAL;
	}

	/** La pregunta de la pantalla («¿hay alguien jugando?») contestada en su primera linea, con cifras. */
	private String worldsSummary()
	{
		if( state.recentServers().isEmpty() )
			return tr( "There are no worlds on this computer yet." );
		long invitations = state.recentServers().stream().filter( entry -> entry.kind() == Kind.INVITATION ).count();
		long live = state.recentServers().stream().filter( this::isLive ).count();
		String open = live == 0 ? tr( "No world is open right now." )
				: live == 1 ? tr( "1 world open right now." ) : tr( "{0} worlds open right now.", live );
		long unknown = state.recentServers().stream().filter( entry -> entry.world() != null && !entry.world().known() ).count();
		if( unknown > 0 )
		{
			String which = state.recentServers().stream().filter( entry -> entry.world() != null && !entry.world().known() )
					.map( ServerEntry::name ).limit( 3 ).collect( java.util.stream.Collectors.joining( ", " ) );
			open += " " + tr( "It is not known about {0}: GitHub is not answering.", which );
		}
		if( invitations == 0 )
			return open;
		return open + " " + (invitations == 1 ? tr( "1 invitation to accept." ) : tr( "{0} invitations to accept.", invitations ));
	}

	private void updateOverview()
	{
		boolean active = state.phase() == Phase.ONLINE || state.phase() == Phase.REMOTE_HOST;
		playersFigure.show( tr( "Players" ), active ? tr( "{0} of {1}", state.onlinePlayers(), state.maxPlayers() ) : "—", "", null );
		updateUptime();
		ramFigure.show( tr( "Memory" ), state.ram().replaceFirst( "(\\d)G$", "$1 GB" ).replaceFirst( "(\\d)M$", "$1 MB" ), "", null );
		showCopyFigure();

		boolean hasAddress = active && !state.joinAddress().isBlank();
		overviewAddress.setFont( hasAddress ? DashboardTheme.mono( TITLE ) : DashboardTheme.font( Font.PLAIN, BODY ) );
		overviewAddress.setForeground( hasAddress ? TEXT : TEXT_MUTED );
		if( hasAddress )
			overviewAddress.setText( state.joinAddress() );
		else if( state.phase() == Phase.REMOTE_HOST )
			overviewAddress.setText( tr( "The host has not published an address." ) );
		else
			overviewAddress.setText( tr( "It appears here when the world is running." ) );
		overviewCopy.setVisible( hasAddress );

		updatePlayers( active );
		if( !hasActivity )
			activityArea.setText( tr( "Nothing has happened yet." ) );
	}

	private void updatePlayers( boolean active )
	{
		String roster;
		if( !state.connectedPlayers().isEmpty() )
			roster = String.join( "\n", state.connectedPlayers() );
		// Un host antiguo contesta cuantos hay pero no quienes: no es lo mismo «no
		// hay nadie» que «no sabemos quien hay»
		else if( active && state.onlinePlayers() > 0 )
			roster = tr( "The host does not say who they are." );
		else if( active )
			roster = tr( "Nobody is inside." );
		else
			roster = tr( "The world is stopped." );
		connectedPlayersArea.setText( roster );
		connectedPlayersArea.setForeground( state.connectedPlayers().isEmpty() ? TEXT_MUTED : TEXT );
	}

	private void showCopyFigure()
	{
		String when = state.lastSync() == null ? "" : When.at( state.lastSync() );
		backupFigure.show( tr( "Copy on GitHub" ), copyWord(), copiesFailing() && !when.isEmpty() ? tr( "last one {0}", when ) : when, copyStatus() );
	}

	/** Con el mundo en marcha mandan las copias que se hacen mientras se juega, no como quedo la de arrancar. */
	private boolean copiesFailing()
	{
		return state.phase() == Phase.ONLINE && health.isBehind();
	}

	private String copyWord()
	{
		return copiesFailing() ? tr( "Behind" ) : syncWord();
	}

	private Status copyStatus()
	{
		if( !copiesFailing() )
			return syncStatus();
		return health.isSerious() ? Status.BAD : Status.WARN;
	}

	/** Sigue los avisos de un mundo; las pruebas le dan los suyos. */
	public void follow( app.WorldHealth health )
	{
		this.health = health;
		updateHealth();
	}

	public void updateHealth()
	{
		boolean serverPage = SERVER_PAGES.contains( activePage );
		healthBanner.show( serverPage ? health.lines() : List.of() );
		updateHeader();
		showCopyFigure();
		updateBackups();
	}

	private void remedy( app.WorldHealth.Line line )
	{
		switch( line.remedy() )
		{
			case RETRY_COPY -> actions.copyNow();
			case RECONNECT -> actions.reconnectPublicAddress();
			case SIGN_IN -> actions.signIntoGitHub();
			case STOP_WORLD -> actions.toggleServer();
			case COPY_REPORT ->
			{
				copyToClipboard( diagnosticsReport() );
				health.settle( line.kind() );
			}
			case UNDERSTOOD -> health.settle( line.kind() );
		}
	}

	/** Que no haya aviso de version nueva puede ser que no la hay o que no se ha podido mirar: se dice cual. */
	private void updateNewVersions()
	{
		Instant answered = app.UpdateChecker.lastAnswer();
		if( app.UpdateChecker.isBlind() )
			Ui.mark( updatesState, Status.WARN, answered == null ? tr( "GitHub has not answered yet" )
					: tr( "Not checked since {0}", When.at( answered ) ) );
		else
			Ui.mark( updatesState, answered == null ? Status.BUSY : Status.OK, answered == null ? tr( "Checking" ) : tr( "You have the latest. Checked {0}", When.at( answered ) ) );
	}

	private void updateBackups()
	{
		Ui.mark( backupState, copyStatus(), copyWord() );
		backupLast.setText( When.at( state.lastSync() ) );
		boolean online = state.phase() == Phase.ONLINE;
		Instant next   = health.copies().next();
		// Con la copia fallando, el boton de volver a intentarlo esta en el aviso de arriba
		backupAction.setVisible( !state.githubAuthenticated() || !copiesFailing() );
		updateCopies();
		backupNextRow.setVisible( online && state.repositoryLinked() );
		boolean stuck = health.copies().failing() && !health.copies().failure().passes();
		backupNext.setText( stuck ? tr( "When that is fixed" ) : next == null ? tr( "When you stop" ) : When.at( next ) );
		backupAccount.setText( state.githubAuthenticated() ? state.githubAccount() : tr( "Not signed in" ) );
		backupRepository.setText( state.repositoryLinked() ? state.repository() : "—" );
		// Con la copia parada, como se copia normalmente no le sirve a nadie
		backupNoteRow.setVisible( !copiesFailing() );
		if( !state.githubAuthenticated() )
		{
			backupAction.setText( tr( "Sign in" ) );
			backupNote.setText( tr( "Sign in to GitHub to keep a private copy of this world." ) );
		}
		else if( online && state.repositoryLinked() )
		{
			backupAction.setText( tr( "Copy now" ) );
			backupNote.setText( next == null ? tr( "It is copied when you stop. To copy while you play, change it in Settings." )
					: tr( "It is copied while you play and again when you stop." ) );
		}
		else if( state.backupFailed() )
		{
			backupAction.setText( tr( "Retry the copy" ) );
			backupNote.setText( tr( "The world is safe on this computer, but GitHub did not confirm the whole copy." ) );
		}
		else if( "OFFLINE".equals( state.syncState() ) )
		{
			backupAction.setText( tr( "Retry now" ) );
			backupNote.setText( tr( "The world is safe on this computer." ) );
		}
		else if( !state.repositoryLinked() )
		{
			backupAction.setText( tr( "Create the copy" ) );
			backupNote.setText( tr( "This world has no copy yet. It is created in a private repository." ) );
		}
		else
		{
			backupAction.setText( tr( "Download the latest" ) );
			backupNote.setText( tr( "It is downloaded before starting and saved when you stop." ) );
		}
	}

	/** Palabra de la copia a partir del codigo interno que dejan los servicios. */
	private String syncWord()
	{
		return switch( state.syncState() )
		{
			case "UP TO DATE" -> tr( "Up to date" );
			case "READY" -> tr( "Linked" );
			case "FAILED" -> tr( "Failed" );
			case "PUSHING", "INITIALIZING" -> tr( "Uploading" );
			case "PULLING" -> tr( "Downloading" );
			case "CHECKING" -> tr( "Checking" );
			case "LOCAL CHANGES" -> tr( "Not copied yet" );
			case "OFFLINE" -> tr( "No connection" );
			case "AUTH REQUIRED" -> tr( "Sign in needed" );
			default -> tr( "No copy" );
		};
	}

	private Status syncStatus()
	{
		return switch( state.syncState() )
		{
			case "UP TO DATE" -> Status.OK;
			case "FAILED" -> Status.BAD;
			case "PUSHING", "INITIALIZING", "PULLING", "CHECKING" -> Status.BUSY;
			case "LOCAL CHANGES", "OFFLINE", "AUTH REQUIRED" -> Status.WARN;
			default -> Status.NONE;
		};
	}

	private void updateNetwork()
	{
		String host = switch( state.phase() )
		{
			case ONLINE -> tr( "You, on this computer" );
			case REMOTE_HOST -> valueOr( state.hostName(), tr( "Another computer" ) );
			case DISCOVERING -> tr( "Checking" );
			default -> tr( "Nobody" );
		};
		networkHost.setText( host );
		networkAddress.setText( valueOr( state.joinAddress(), "—" ) );
		networkPort.setText( state.port() );
		networkNameValue.setText( state.networkName() );
		// Quien no ha puesto nombre a la red no juega por VPN: esas dos lineas le sobran
		boolean usesVpn = !DEFAULT_NETWORK.equals( state.networkName() ) && !"—".equals( state.networkName() );
		vpnAddressRow.setVisible( usesVpn );
		vpnNameRow.setVisible( usesVpn );
	}

	private void updateSettings()
	{
		settingsPathValue.setText( state.serverPath() );
		settingsPathValue.setToolTipText( state.serverPath() );
		updatePublicUrl();
		if( settingsDirty )
			return;
		quietly( () ->
		{
			settingsNetworkInput.setText( known( state.networkName() ) );
			settingsPortInput.setText( known( state.port() ) );
			settingsRamInput.setText( known( state.ram() ) );
			settingsMaxPlayersInput.setText( state.serverLoaded() ? Integer.toString( state.maxPlayers() ) : "" );
		} );
	}

	private static String known( String value )
	{
		return "—".equals( value ) ? "" : value;
	}

	/** Nadie lo tiene abierto y no hay nada en marcha: se puede tocar sin pisar a nadie. */
	private boolean worldIdle()
	{
		return state.serverLoaded() && !state.phase().isBusy() && state.phase() != Phase.ONLINE && state.phase() != Phase.REMOTE_HOST;
	}

	private boolean canPull()
	{
		// Con la copia fallida lo ultimo jugado solo esta aqui: primero se sube
		return worldIdle() && state.githubAuthenticated() && state.repositoryLinked() && !state.backupFailed();
	}

	private void updateActionAvailability()
	{
		boolean busy = state.phase().isBusy();
		boolean idle = worldIdle();
		playAction.setVisible( state.serverLoaded() );
		playAction.setEnabled( !busy && openedEntry().filter( MinecraftDashboard::playable ).isPresent() );
		primaryAction.setVisible( state.serverLoaded() );
		primaryAction.setEnabled( state.serverLoaded() && !busy && state.phase() != Phase.REMOTE_HOST );
		scanButton.setEnabled( !busy );
		commandInput.setEnabled( state.phase() == Phase.ONLINE );
		backupAction.setEnabled( !state.githubAuthenticated() || idle || state.phase() == Phase.ONLINE && state.repositoryLinked() );
		// Con el mundo en otro ordenador no se arranca nada: se entra en el suyo
		playAction.setText( state.phase() == Phase.REMOTE_HOST ? tr( "Go in" ) : tr( "Play" ) );
		inviteButton.setVisible( state.githubAuthenticated() && state.repositoryLinked() );
		importButton.setEnabled( idle );
		settingsFields().forEach( field -> field.setEnabled( idle ) );
		settingsAutoSave.setEnabled( idle );
		publicUrlCheck.setEnabled( idle );
		saveSettingsButton.setEnabled( idle && settingsDirty );
		updateSettingsStatus();
	}

	private void updateSettingsStatus()
	{
		settingsStatus.setIcon( null );
		settingsStatus.setForeground( TEXT_MUTED );
		if( state.serverLoaded() && !worldIdle() )
			settingsStatus.setText( tr( "Stop the world to change this." ) );
		else if( settingsDirty )
		{
			settingsStatus.setText( tr( "Not saved yet" ) );
			settingsStatus.setForeground( WARN );
		}
		else
			settingsStatus.setText( tr( "Used the next time it starts." ) );
	}

	// ---- FASE 8 — La lista de mundos ----------------------------------------

	private void updateServers()
	{
		List<ServerEntry> incoming = state.recentServers();
		// Reconstruir filas y escuchas en cada refresco (cada pocos segundos durante
		// horas) es trabajo tirado: solo se rehace cuando la lista cambia de verdad
		List<ServerEntry> shown = new ArrayList<>( incoming );
		shown.sort( Comparator.comparingInt( this::rank ) );
		if( shown.equals( renderedServerEntries ) )
			return;
		renderedServerEntries = shown;
		serversList.removeAll();
		serversList.add( shown.isEmpty() ? buildWelcome() : buildWorldTable( shown ) );
		serversList.revalidate();
		serversList.repaint();
	}

	/** Primero lo que pide algo o se puede jugar ya; lo que solo esta en GitHub, al final. */
	private int rank( ServerEntry entry )
	{
		if( entry.kind() == Kind.INVITATION )
			return 0;
		if( isLive( entry ) )
			return 1;
		if( entry.selected() )
			return 2;
		return entry.remoteOnly() ? 4 : 3;
	}

	private boolean isLive( ServerEntry entry )
	{
		return entry.world() != null && entry.world().live();
	}

	private JPanel buildWorldTable( List<ServerEntry> entries )
	{
		JPanel head = Ui.columns( 12, WORLD_COLUMNS, Ui.caption( tr( "World" ) ), Ui.caption( tr( "Type" ) ),
				Ui.caption( tr( "Who has it open" ) ), Ui.caption( tr( "State" ) ), Ui.caption( "" ), Ui.caption( "" ) );
		head.setBorder( BorderFactory.createCompoundBorder( Ui.bottomLine(), BorderFactory.createEmptyBorder( 10, 16, 10, 8 ) ) );
		JPanel table = Ui.block( null, null, head );
		for( ServerEntry entry : entries )
			table.add( worldRow( entry ) );
		return table;
	}

	private JPanel worldRow( ServerEntry entry )
	{
		JLabel name = DashboardTheme.label( entry.name(), TEXT, BODY, Font.BOLD );
		JLabel kind = Ui.dim( kindWord( entry ) );
		JLabel host = Ui.dim( hostWord( entry ) );
		JLabel mark = Ui.text( "" );
		markWorld( mark, entry );
		for( JLabel cell : List.of( name, kind, host ) )
			cell.setToolTipText( cell == name ? entry.path() : cell.getText() );

		Component action = rowAction( entry );
		// Una invitacion no tiene mas que aceptarla; el hueco se queda para no mover las columnas
		Component more = entry.kind() == Kind.INVITATION ? Ui.stack( 0 )
				: Ui.menu( tr( "More actions" ), menu -> fillWorldMenu( menu, entry ) );

		JPanel row = Ui.columns( 12, WORLD_COLUMNS, name, kind, host, mark, action, more );
		row.setBorder( BorderFactory.createCompoundBorder( Ui.bottomLine(), BorderFactory.createEmptyBorder( 8, 16, 7, 8 ) ) );
		row.setBackground( HOVER_BACKGROUND );
		if( entry.kind() == Kind.LOCAL )
			openOnClick( row, List.of( name, kind, host, mark ), entry );
		return row;
	}

	/** La fila entera entra en el mundo; el fondo al pasar dice que se puede pulsar. */
	private void openOnClick( JPanel row, List<JLabel> cells, ServerEntry entry )
	{
		MouseAdapter open = new MouseAdapter()
		{
			@Override
			public void mouseClicked( MouseEvent event )
			{
				openWorld( entry );
			}
			@Override
			public void mouseEntered( MouseEvent event )
			{
				row.setOpaque( true );
				row.repaint();
			}
			@Override
			public void mouseExited( MouseEvent event )
			{
				row.setOpaque( false );
				row.repaint();
			}
		};
		row.setCursor( Cursor.getPredefinedCursor( Cursor.HAND_CURSOR ) );
		row.addMouseListener( open );
		// Un rotulo con texto de ayuda se queda los clics: hay que escucharlos tambien ahi
		cells.forEach( cell -> cell.addMouseListener( open ) );
	}

	private void openWorld( ServerEntry entry )
	{
		if( entry.selected() )
			showPage( Page.OVERVIEW );
		else
			actions.selectServer( entry.path() );
	}

	private static String kindWord( ServerEntry entry )
	{
		String version = entry.world() == null || entry.world().version() == null ? "" : " " + entry.world().version();
		return switch( entry.kind() )
		{
			case LOCAL, BROKEN -> entry.loader() + version;
			case OWN_REMOTE -> tr( "On GitHub" );
			case SHARED_REMOTE -> tr( "Shared" );
			case INVITATION -> tr( "Invitation" );
		};
	}

	private static String hostWord( ServerEntry entry )
	{
		if( entry.kind() == Kind.INVITATION )
			return tr( "Invited by {0}", entry.inviter() );
		World world = entry.world();
		if( world == null || !world.live() )
			return "—";
		String who = world.mine() ? tr( "You" ) : valueOr( world.host(), "—" );
		return world.online() >= 0 && world.max() > 0 ? tr( "{0}, {1} of {2}", who, world.online(), world.max() ) : who;
	}

	private static void markWorld( JLabel mark, ServerEntry entry )
	{
		if( entry.kind() == Kind.INVITATION )
			Ui.mark( mark, Status.WARN, tr( "To accept" ) );
		else if( entry.kind() == Kind.BROKEN )
			Ui.mark( mark, Status.WARN, tr( "Cannot start" ) );
		else if( entry.world() != null && !entry.world().known() )
			Ui.mark( mark, Status.WARN, tr( "No answer" ) );
		else if( entry.world() != null )
			Ui.mark( mark, entry.world().live() ? Status.OK : Status.NONE, entry.world().live() ? tr( "Open now" ) : tr( "Free" ) );
		else
			Ui.mark( mark, Status.NONE, entry.remoteOnly() ? tr( "Checking" ) : tr( "Only here" ) );
	}

	/** Lo UNICO que se hace casi siempre con esa fila; el resto esta en «…». */
	private Component rowAction( ServerEntry entry )
	{
		if( entry.kind() == Kind.INVITATION )
			return Ui.button( tr( "Accept" ), ButtonKind.PRIMARY, () -> actions.acceptInvitation( entry ) );
		if( playable( entry ) )
			return Ui.button( tr( "Play" ), isLive( entry ) ? ButtonKind.PRIMARY : ButtonKind.SECONDARY, () -> actions.playWorld( entry ) );
		if( entry.remoteOnly() )
			return Ui.button( tr( "Download" ), ButtonKind.SECONDARY, () -> actions.downloadWorld( entry ) );
		// «Entrar» aqui sonaria a que se puede jugar: lo util es volver a preguntar a GitHub
		if( entry.world() != null && !entry.world().known() )
			return Ui.button( tr( "Retry now" ), ButtonKind.SECONDARY, actions::refreshNetwork );
		return Ui.button( tr( "Enter" ), ButtonKind.SECONDARY, () -> openWorld( entry ) );
	}

	void fillWorldMenu( JPopupMenu menu, ServerEntry entry )
	{
		World world = entry.world();
		boolean joinable = world != null && world.joinable();
		if( !entry.remoteOnly() )
			menu.add( Ui.item( tr( "Enter" ), () -> openWorld( entry ) ) );
		else
			menu.add( Ui.item( tr( "Download to this computer" ), () -> actions.downloadWorld( entry ) ) );
		if( world != null )
		{
			menu.add( Ui.item( tr( "Copy address" ), () -> copyToClipboard( world.address() ) ) ).setEnabled( joinable );
			// Avisa al grupo por GitHub: «quiero jugar aqui, ¿alguien lo abre?»
			menu.add( Ui.item( tr( "Tell the others I want to play" ), () -> actions.wantToPlay( entry ) ) ).setEnabled( !world.live() );
		}
		if( entry.remoteOnly() )
		{
			menu.addSeparator();
			menu.add( Ui.item( tr( "Hide from this list" ), () -> actions.hideWorld( entry ) ) );
		}
	}

	/** Lo que ve quien llega nuevo: las tres maneras de tener un mundo, cada una con su boton. */
	private JPanel buildWelcome()
	{
		boolean signedIn = state.githubAuthenticated();
		return Ui.block( new JLabel( tr( "Start here" ) ), null,
				welcomeLine( tr( "Create a new world" ), tr( "Choose the Minecraft version and whether it has mods." ),
						Ui.button( tr( "Create" ), ButtonKind.PRIMARY, actions::createServer ) ),
				welcomeLine( tr( "Open one you already have" ), tr( "Choose the server folder." ),
						Ui.button( tr( "Open folder" ), ButtonKind.SECONDARY, actions::openServer ) ),
				welcomeLine( tr( "Join a friend's world" ),
						signedIn ? tr( "Ask them to invite {0}. The invitation appears here.", state.githubAccount() )
								: tr( "Sign in to GitHub and their invitation appears here." ),
						signedIn ? Ui.button( tr( "Check now" ), ButtonKind.SECONDARY, actions::refreshNetwork )
								: Ui.button( tr( "Sign in" ), ButtonKind.SECONDARY, actions::signIntoGitHub ) ) );
	}

	private static JPanel welcomeLine( String title, String detail, UiButton button )
	{
		JPanel copy = Ui.stack( 4, DashboardTheme.label( title, TEXT, BODY, Font.BOLD ), Ui.dim( detail ) );
		JPanel line = Ui.columns( 16, new double[]{ -1, 0 }, copy, button );
		line.setBorder( BorderFactory.createCompoundBorder( Ui.bottomLine(), BorderFactory.createEmptyBorder( 14, 16, 14, 16 ) ) );
		return line;
	}

	// ---- FASE 9 — Portapapeles e informe ------------------------------------

	private void copyAddress( UiButton button )
	{
		copyToClipboard( state.joinAddress() );
		confirmCopied( button, () -> tr( "Copy" ) );
	}

	/** Confirmacion breve en el propio boton: sin ventana que cerrar. */
	private static void confirmCopied( UiButton button, java.util.function.Supplier<String> usual )
	{
		button.setText( tr( "Copied" ) );
		button.revalidate();
		Timer revert = new Timer( 1500, event ->
		{
			button.setText( usual.get() );
			button.revalidate();
		} );
		revert.setRepeats( false );
		revert.start();
	}

	/**
	 * Informe listo para pegar en un chat: version, sistema, estado del mundo y
	 * las ultimas lineas de actividad. Sin datos sensibles: ni token, ni rutas, ni
	 * contenido del mundo.
	 */
	String diagnosticsReport()
	{
		StringBuilder report = new StringBuilder();
		report.append( "Endershare " ).append( app.UpdateChecker.currentVersion() )
				.append( " · " ).append( System.getProperty( "os.name", "?" ) )
				.append( ' ' ).append( System.getProperty( "os.version", "" ) ).append( '\n' );
		report.append( "Phase: " ).append( state.phase().name() )
				.append( " · Sync: " ).append( state.syncState() )
				.append( " · Server: " ).append( state.serverName() )
				.append( " · Loader: " ).append( state.loader() ).append( '\n' );
		report.append( "Host: " ).append( valueOr( state.hostName(), "—" ) )
				.append( " · Repo: " ).append( state.repository() ).append( '\n' );
		if( !state.errorMessage().isBlank() )
			report.append( "Error: " ).append( state.errorMessage() ).append( '\n' );
		health.lines().forEach( line -> report.append( line.severity() ).append( ' ' ).append( line.kind() ).append( ": " )
				.append( line.what() ).append( '\n' ) );
		app.Log.recentEvents( 25 ).forEach( line -> report.append( line ).append( '\n' ) );
		if( hasActivity )
			report.append( "--- recent activity ---\n" ).append( activityArea.getText() ).append( '\n' );
		return report.toString();
	}

	private static void copyToClipboard( String value )
	{
		try
		{
			java.awt.Toolkit.getDefaultToolkit().getSystemClipboard()
					.setContents( new java.awt.datatransfer.StringSelection( value ), null );
		}
		catch( Exception clipboardFailure )
		{
			// Sin portapapeles (headless, permisos): no hay nada util que hacer
		}
	}

	// ---- FASE 10 — Para las pruebas -----------------------------------------

	boolean navigationButtonVisible( Page page )
	{
		return navigationButtons.get( page ).isVisible();
	}

	String serverNavHeaderText()
	{
		return serverNavHeader.getText();
	}

	Container worldsList()
	{
		return serversList;
	}

	// ---- FASE 11 — Piezas propias de esta pantalla --------------------------

	private static JPanel page( Component... blocks )
	{
		JPanel page = new DashboardPage();
		page.setBackground( APP_BACKGROUND );
		page.setBorder( BorderFactory.createEmptyBorder( 0, Ui.PAGE_PAD, Ui.PAGE_PAD, Ui.PAGE_PAD ) );
		for( Component block : blocks )
			page.add( block );
		return page;
	}

	private static JComponent wrapPage( JPanel page )
	{
		JScrollPane scroll = Ui.scroll( page, APP_BACKGROUND );
		scroll.setHorizontalScrollBarPolicy( ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER );
		return scroll;
	}

	private static void configureLog( JTextArea area )
	{
		area.setEditable( false );
		area.setFont( DashboardTheme.mono( LABEL ) );
		area.setForeground( TEXT );
		area.setBackground( PANEL_BACKGROUND );
		area.setBorder( BorderFactory.createEmptyBorder( 12, 14, 12, 14 ) );
		area.setLineWrap( false );
	}

	private static String valueOr( String value, String fallback )
	{
		return value == null || value.isBlank() ? fallback : value;
	}

	/** El cuadro de la marca, en el azul de acento. */
	private static final class AccentSquare implements javax.swing.Icon
	{
		@Override
		public void paintIcon( Component component, Graphics graphics, int x, int y )
		{
			graphics.setColor( DashboardTheme.ACCENT );
			graphics.fillRect( x, y, 9, 9 );
		}

		@Override
		public int getIconWidth()
		{
			return 9;
		}

		@Override
		public int getIconHeight()
		{
			return 9;
		}
	}

	/**
	 * Una cifra con su rotulo. Baja de tamaño si no cabe: recortar un dato es peor
	 * que enseñarlo mas pequeño.
	 */
	private static final class Figure extends JPanel
	{
		private final JLabel label = Ui.caption( "" );
		private final JLabel value = DashboardTheme.label( "—", TEXT, FIGURE, Font.BOLD );
		private final JLabel detail = Ui.caption( " " );

		private Figure()
		{
			super( new view.components.Layouts.Stack( 6 ) );
			setBackground( PANEL_BACKGROUND );
			setBorder( BorderFactory.createCompoundBorder( BorderFactory.createMatteBorder( 0, 0, 0, 1, HAIRLINE ),
					BorderFactory.createEmptyBorder( 14, 16, 12, 16 ) ) );
			add( label );
			add( value );
			add( detail );
		}

		/** {@code status} null = cifra sin estado. */
		private void show( String name, String figure, String note, Status status )
		{
			label.setText( name );
			value.setText( figure );
			value.setForeground( status == Status.BAD || status == Status.WARN ? status.color() : TEXT );
			value.setIcon( status == null ? null : status.icon() );
			value.setIconTextGap( 9 );
			detail.setText( note.isBlank() ? " " : note );
			fit();
		}

		@Override
		public void doLayout()
		{
			fit();
			super.doLayout();
		}

		private void fit()
		{
			if( getWidth() <= 0 )
				return;
			int available = getWidth() - 33 - (value.getIcon() == null ? 0 : 18);
			int size = FIGURE;
			while( size > BODY && value.getFontMetrics( DashboardTheme.font( Font.BOLD, size ) ).stringWidth( value.getText() ) > available )
				size--;
			if( value.getFont().getSize() != size )
				value.setFont( DashboardTheme.font( Font.BOLD, size ) );
		}

		// El hueco de la cifra es siempre el mismo: si no, una fila con un valor
		// largo descolocaria a las demas
		@Override
		public Dimension getPreferredSize()
		{
			return new Dimension( 120, 104 );
		}
	}

	/** Pagina que sigue siempre el ancho de la ventana y mide su alto con el, que es lo que piden los textos largos. */
	static final class DashboardPage extends JPanel implements Scrollable
	{
		DashboardPage()
		{
			super( new view.components.Layouts.Stack( Ui.GAP ) );
		}

		@Override
		public Dimension getPreferredSize()
		{
			if( getParent() instanceof JViewport viewport && viewport.getWidth() > 0 && viewport.getWidth() != getWidth() )
				setSize( viewport.getWidth(), getHeight() );
			return super.getPreferredSize();
		}

		@Override
		public Dimension getPreferredScrollableViewportSize()
		{
			return getPreferredSize();
		}

		@Override
		public int getScrollableUnitIncrement( Rectangle visibleRect, int orientation, int direction )
		{
			return 16;
		}

		@Override
		public int getScrollableBlockIncrement( Rectangle visibleRect, int orientation, int direction )
		{
			return Math.max( 48, visibleRect.height - 48 );
		}

		@Override
		public boolean getScrollableTracksViewportWidth()
		{
			return true;
		}

		@Override
		public boolean getScrollableTracksViewportHeight()
		{
			return false;
		}
	}
}
