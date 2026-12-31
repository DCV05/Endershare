package view.dashboard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.UiSettings;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import view.dashboard.MinecraftDashboard.Actions;
import view.dashboard.MinecraftDashboard.Kind;
import view.dashboard.MinecraftDashboard.Page;
import view.dashboard.MinecraftDashboard.Phase;
import view.dashboard.MinecraftDashboard.ServerEntry;
import view.dashboard.MinecraftDashboard.SettingsDraft;
import view.dashboard.MinecraftDashboard.State;
import view.dashboard.MinecraftDashboard.World;

import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JMenuItem;
import javax.swing.JPopupMenu;
import javax.swing.SwingUtilities;
import javax.swing.text.JTextComponent;
import java.awt.Component;
import java.awt.Container;
import java.awt.Dimension;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** La interfaz con estados de mentira: lo que se lee, lo que se puede pulsar y lo que pide al controlador. */
class MinecraftDashboardTest
{
	private static final World FREE = World.free();
	private static final World LIVE = new World( true, false, "Vikkavv", 2, 4, "1.19", "farm.ply.gg:123" );

	@TempDir
	Path dataDirectory;

	/** Lo que la interfaz ha pedido, en orden: «accion:argumento». */
	private final List<String> asked = new ArrayList<>();
	private SettingsDraft saved;

	@BeforeAll
	static void installTheme() throws Exception
	{
		SwingUtilities.invokeAndWait( DashboardTheme::install );
	}

	@BeforeEach
	void isolatePreferences()
	{
		System.setProperty( "endershare.dataDirectory", dataDirectory.toString() );
	}

	@AfterEach
	void backToEnglish()
	{
		UiSettings.setLanguage( UiSettings.Language.ENGLISH );
		System.clearProperty( "endershare.dataDirectory" );
	}

	// ---- El mundo abierto ---------------------------------------------------

	@Test
	void runningWorldShowsItsRealFiguresAndTheAddressToJoin() throws Exception
	{
		MinecraftDashboard dashboard = open( state( Phase.ONLINE ).players( List.of( "Alex", "Steve" ) ).address( "farm.ply.gg:123" ) );
		show( dashboard, Page.OVERVIEW );
		String text = visibleText( dashboard );
		assertTrue( text.contains( "2 of 20" ), text );
		assertTrue( text.contains( "farm.ply.gg:123" ), text );
		assertTrue( text.contains( "Alex" ) && text.contains( "Steve" ), text );
		assertEquals( "Stop world", dashboard.primaryActionButton().getText() );
		assertTrue( dashboard.commandInput().isEnabled() );
	}

	@Test
	void unknownValuesStayExplicitInsteadOfBecomingZero() throws Exception
	{
		MinecraftDashboard dashboard = open( state( Phase.OFFLINE ) );
		show( dashboard, Page.OVERVIEW );
		String text = visibleText( dashboard );
		assertTrue( text.contains( "—" ), text );
		assertFalse( text.contains( "0 of 20" ), "Un mundo parado no tiene «0 jugadores»: no se sabe\n" + text );
	}

	@Test
	void worldCannotBeStartedWhileBusyOrOpenElsewhere() throws Exception
	{
		MinecraftDashboard dashboard = open( state( Phase.SYNCING ) );
		assertFalse( dashboard.primaryActionButton().isEnabled() );
		assertEquals( "Syncing", dashboard.primaryActionButton().getText() );
		update( dashboard, state( Phase.REMOTE_HOST ) );
		assertFalse( dashboard.primaryActionButton().isEnabled() );
	}

	@Test
	void startAndConsoleCommandsReachTheController() throws Exception
	{
		MinecraftDashboard dashboard = open( state( Phase.OFFLINE ) );
		SwingUtilities.invokeAndWait( dashboard.primaryActionButton()::doClick );
		update( dashboard, state( Phase.ONLINE ) );
		SwingUtilities.invokeAndWait( () ->
		{
			dashboard.commandInput().setText( "list" );
			dashboard.commandInput().postActionEvent();
		} );
		assertEquals( List.of( "toggle", "command:list" ), asked );
		assertEquals( "", dashboard.commandInput().getText() );
	}

	@Test
	void worldPagesExistOnlyWithAWorldOpen() throws Exception
	{
		MinecraftDashboard dashboard = open( State.empty( List.of() ) );
		assertTrue( dashboard.navigationButtonVisible( Page.SERVERS ) );
		assertTrue( dashboard.navigationButtonVisible( Page.PREFERENCES ) );
		assertFalse( dashboard.navigationButtonVisible( Page.CONSOLE ) );
		assertFalse( dashboard.commandInput().isEnabled() );

		update( dashboard, state( Phase.OFFLINE ) );
		assertTrue( dashboard.navigationButtonVisible( Page.CONSOLE ) );
		assertEquals( "minecraft-friends", dashboard.serverNavHeaderText() );
	}

	@Test
	void failedCopyIsToldInItsOwnBannerWithTheWayOut() throws Exception
	{
		MinecraftDashboard dashboard = open( state( Phase.ERROR ).sync( "FAILED" ).error( "GitHub said no" ) );
		show( dashboard, Page.OVERVIEW );
		assertTrue( visibleText( dashboard ).contains( "GitHub said no" ) );
		click( dashboard, "Retry the copy" );
		assertEquals( List.of( "createRepository" ), asked );
	}

	/** Mientras se juega manda lo que pasa ahora, no como quedo la copia de arrancar. */
	@Test
	void aCopyFailingWhileYouPlayIsNotShownAsUpToDate() throws Exception
	{
		app.WorldHealth health = app.WorldHealth.current();
		health.worldOpened();
		MinecraftDashboard dashboard = open( state( Phase.ONLINE ) );
		show( dashboard, Page.OVERVIEW );
		assertTrue( visibleText( dashboard ).contains( "Up to date" ) );
		try
		{
			health.copyFailed( app.Failure.GITHUB_DOWN );
			SwingUtilities.invokeAndWait( dashboard::updateHealth );
			String text = visibleText( dashboard );
			assertFalse( text.contains( "Up to date" ), text );
			assertTrue( text.contains( "Behind" ) && text.contains( "GitHub is not answering" ), text );
			click( dashboard, "Retry now" );
			assertEquals( List.of( "copyNow" ), asked );

			// En la pagina de la copia, un solo boton para lo mismo
			show( dashboard, Page.BACKUPS );
			assertFalse( visibleText( dashboard ).contains( "Copy now" ) );
			health.copied();
			SwingUtilities.invokeAndWait( dashboard::updateHealth );
			assertTrue( visibleText( dashboard ).contains( "Up to date" ) );
		}
		finally
		{
			health.worldOpened();
		}
	}

	/** Con lo jugado perdiendose no hay un «en marcha» en verde ni un «ya se puede entrar» al lado. */
	@Test
	void nothingLooksFineWhileTheGameIsBeingLost() throws Exception
	{
		app.WorldHealth health = app.WorldHealth.current();
		app.Notifier.setBackendForTests( ( title, message ) ->
		{
		} );
		health.worldOpened();
		MinecraftDashboard dashboard = open( state( Phase.ONLINE ) );
		show( dashboard, Page.OVERVIEW );
		assertTrue( visibleText( dashboard ).contains( "Running" ) );
		try
		{
			health.raise( app.WorldHealth.Kind.CHANGED_BELOW, app.WorldHealth.Severity.SERIOUS, app.WorldHealth.Remedy.STOP_WORLD, () -> "files changed" );
			SwingUtilities.invokeAndWait( dashboard::updateHealth );
			String text = visibleText( dashboard );
			assertTrue( text.contains( "files changed" ) && text.contains( "Needs attention" ), text );
			assertFalse( text.contains( "Running" ) || text.contains( "detail" ), text );
		}
		finally
		{
			health.worldOpened();
			app.Notifier.setBackendForTests( null );
		}
	}

	@Test
	void theSameActivityTakesOneLineAndKeepsTheRest() throws Exception
	{
		MinecraftDashboard dashboard = open( state( Phase.ONLINE ) );
		show( dashboard, Page.OVERVIEW );
		SwingUtilities.invokeAndWait( () ->
		{
			dashboard.appendActivity( "19:10  Public address ready" );
			for( String minute : List.of( "19:21", "19:31", "19:41" ) )
				dashboard.appendActivity( minute + "  World copied" );
			dashboard.appendActivity( "19:42  Alex joined" );
			dashboard.appendActivity( "19:51  World copied" );
		} );
		String text = visibleText( dashboard );
		assertTrue( text.contains( "19:10  Public address ready\n19:41  World copied, 3 times since 19:21\n19:42  Alex joined\n19:51  World copied" ), text );
	}

	@Test
	void aWorldGitHubSaysNothingAboutIsNotFree() throws Exception
	{
		MinecraftDashboard dashboard = open( state( Phase.OFFLINE )
				.worlds( List.of( new ServerEntry( "farm", "/w/farm", "Fabric", Kind.LOCAL, false, World.unknown(), null, null ) ) ) );
		show( dashboard, Page.SERVERS );
		String text = visibleText( dashboard );
		assertTrue( text.contains( "No answer" ) && !text.contains( "Free" ), text );
		assertTrue( text.contains( "It is not known about" ), text );
		assertEquals( List.of( "Retry now" ), rowButtons( dashboard ), "no se arranca un mundo que puede tener otro" );
	}

	@Test
	void whenNobodyCanJoinThereIsAButtonToCallAgain() throws Exception
	{
		MinecraftDashboard dashboard = open( state( Phase.ONLINE ) );
		show( dashboard, Page.OVERVIEW );
		app.WorldHealth health = app.WorldHealth.current();
		health.worldOpened();
		try
		{
			health.raise( app.WorldHealth.Kind.NOT_REACHABLE, app.WorldHealth.Severity.WARNING, app.WorldHealth.Remedy.RECONNECT, () -> "nobody can join" );
			SwingUtilities.invokeAndWait( dashboard::updateHealth );
			String text = visibleText( dashboard );
			assertTrue( text.contains( "nobody can join" ) && !text.contains( "detail" ), text );
			click( dashboard, "Retry now" );
			assertTrue( asked.contains( "reconnect" ), asked.toString() );
		}
		finally
		{
			health.worldOpened();
		}
	}

	@Test
	void earlierCopiesAreSeenAlwaysAndTouchedOnlyWithTheWorldStopped() throws Exception
	{
		jgit.WorldCopies.Copy newest = new jgit.WorldCopies.Copy( "now", java.time.Instant.now(), "DCV05" );
		jgit.WorldCopies.Copy copy = new jgit.WorldCopies.Copy( "abc", java.time.Instant.now().minusSeconds( 900 ), "Vikkavv" );
		MinecraftDashboard dashboard = open( state( Phase.ONLINE ) );
		show( dashboard, Page.BACKUPS );
		assertTrue( asked.contains( "findCopies" ) );
		SwingUtilities.invokeAndWait( () -> dashboard.showCopies( List.of( newest, copy ), "" ) );
		String text = visibleText( dashboard );
		assertTrue( text.contains( "Vikkavv" ) && text.contains( "has to be stopped" ) && !text.contains( "Go back" ), text );

		update( dashboard, state( Phase.OFFLINE ) );
		click( dashboard, "Go back" );
		assertTrue( asked.contains( "goBackTo:abc" ) );

		// Lo de otro ordenador subido despues de la ultima mia: se ofrece, y la de ahora no
		jgit.WorldCopies.Copy aside = new jgit.WorldCopies.Copy( "aside", java.time.Instant.now(), "GusanoFurioso", jgit.WorldCopies.Origin.ASIDE );
		SwingUtilities.invokeAndWait( () -> dashboard.showCopies( List.of( aside, newest, copy ), "" ) );
		assertTrue( visibleText( dashboard ).contains( "GusanoFurioso" ) );
		click( dashboard, "Go back" );
		assertTrue( asked.contains( "goBackTo:aside" ) && !asked.contains( "goBackTo:now" ), asked.toString() );

		SwingUtilities.invokeAndWait( () -> dashboard.showCopies( List.of(), "They could not be read: GitHub is not answering." ) );
		assertTrue( visibleText( dashboard ).contains( "GitHub is not answering" ) );
	}

	// ---- La lista de mundos -------------------------------------------------

	@Test
	void eachRowOffersTheOneThingToDoWithIt() throws Exception
	{
		MinecraftDashboard dashboard = open( state( Phase.OFFLINE ).worlds( List.of(
				remote( "remote", Kind.OWN_REMOTE, FREE ),
				new ServerEntry( "local", "/tmp/local", "Fabric", false ),
				remote( "live", Kind.SHARED_REMOTE, LIVE ),
				new ServerEntry( "invited", "Vikkavv/invited", null, Kind.INVITATION, false, null, "Vikkavv", 7L ) ) ) );
		// Primero lo que pide algo, luego lo que se puede jugar ya; GitHub, al final
		assertEquals( List.of( "Accept", "Play", "Play", "Download" ), rowButtons( dashboard ) );
		String text = visibleText( dashboard.worldsList() );
		assertTrue( text.contains( "Vikkavv, 2 of 4" ), text );
		assertTrue( text.contains( "Invited by Vikkavv" ), text );

		for( String action : List.of( "Accept", "Play", "Download" ) )
			click( dashboard.worldsList(), action );
		assertEquals( List.of( "accept:invited", "play:live", "download:remote" ), asked );
	}

	@Test
	void aLiveWorldWithoutAddressDoesNotPromiseToLetYouIn() throws Exception
	{
		World noAddress = new World( true, false, "Vikkavv", -1, -1, null, null );
		MinecraftDashboard dashboard = open( state( Phase.OFFLINE ).worlds( List.of( remote( "live", Kind.SHARED_REMOTE, noAddress ) ) ) );
		assertEquals( List.of( "Download" ), rowButtons( dashboard ) );
		assertFalse( menuItem( dashboard, remote( "live", Kind.SHARED_REMOTE, noAddress ), "Copy address" ).isEnabled() );
	}

	@Test
	void theRestOfTheActionsAreInTheRowMenu() throws Exception
	{
		MinecraftDashboard dashboard = open( state( Phase.OFFLINE ) );
		ServerEntry free = remote( "remote", Kind.OWN_REMOTE, FREE );
		JMenuItem want = menuItem( dashboard, free, "Tell the others I want to play" );
		assertTrue( want.isEnabled() );
		SwingUtilities.invokeAndWait( want::doClick );
		assertEquals( List.of( "want:remote" ), asked );
		assertFalse( menuItem( dashboard, remote( "live", Kind.OWN_REMOTE, LIVE ), "Tell the others I want to play" ).isEnabled() );
	}

	@Test
	void rowsAreReusedWhileTheListDoesNotChange() throws Exception
	{
		List<ServerEntry> worlds = List.of( new ServerEntry( "one", "/tmp/one", "Fabric", true ) );
		MinecraftDashboard dashboard = open( state( Phase.OFFLINE ).worlds( worlds ) );
		Component first = dashboard.worldsList().getComponent( 0 );
		update( dashboard, state( Phase.OFFLINE ).worlds( worlds ) );
		assertSame( first, dashboard.worldsList().getComponent( 0 ) );
		update( dashboard, state( Phase.OFFLINE ).worlds( List.of( worlds.get( 0 ), new ServerEntry( "two", "/tmp/two", "Forge", false ) ) ) );
		assertNotEquals( first, dashboard.worldsList().getComponent( 0 ) );
	}

	@Test
	void whoeverArrivesNewSeesTheThreeWaysToGetAWorld() throws Exception
	{
		MinecraftDashboard dashboard = open( State.empty( List.of() ) );
		for( String way : List.of( "Create", "Open folder", "Sign in" ) )
			click( dashboard.worldsList(), way );
		assertEquals( List.of( "create", "open", "signIn" ), asked );
	}

	// ---- Ajustes ------------------------------------------------------------

	@Test
	void settingsAreValidatedAndSavedAndLockedWhileRunning() throws Exception
	{
		MinecraftDashboard dashboard = open( state( Phase.OFFLINE ) );
		SwingUtilities.invokeAndWait( () ->
		{
			dashboard.showAutoSave( 30 * 60 );
			dashboard.settingsPortInput().setText( "99999" );
			dashboard.saveSettingsButton().doClick();
		} );
		assertEquals( null, saved, "Un puerto imposible no puede llegar al controlador" );
		SwingUtilities.invokeAndWait( () ->
		{
			dashboard.settingsNetworkInput().setText( "friends-vpn" );
			dashboard.settingsPortInput().setText( "25570" );
			dashboard.settingsRamInput().setText( "2g" );
			dashboard.settingsMaxPlayersInput().setText( "12" );
			dashboard.saveSettingsButton().doClick();
		} );
		assertEquals( new SettingsDraft( "friends-vpn", 25570, "2G", 12, 30 * 60, false ), saved );

		update( dashboard, state( Phase.ONLINE ) );
		assertFalse( dashboard.settingsPortInput().isEnabled() );
		assertFalse( dashboard.saveSettingsButton().isEnabled() );
	}

	@Test
	void unsavedEditsSurviveARefreshButNeverMoveToAnotherWorld() throws Exception
	{
		MinecraftDashboard dashboard = open( state( Phase.OFFLINE ) );
		SwingUtilities.invokeAndWait( () -> dashboard.settingsPortInput().setText( "30000" ) );
		update( dashboard, state( Phase.OFFLINE ) );
		assertEquals( "30000", dashboard.settingsPortInput().getText() );

		update( dashboard, state( Phase.OFFLINE ).path( "/servers/other" ) );
		assertEquals( "25565", dashboard.settingsPortInput().getText() );
		assertFalse( dashboard.saveSettingsButton().isEnabled() );
	}

	// ---- Idioma, tema y reparto ---------------------------------------------

	@Test
	void changingLanguageRewritesEverythingAndKeepsWhatWasGoingOn() throws Exception
	{
		MinecraftDashboard dashboard = open( state( Phase.OFFLINE ) );
		show( dashboard, Page.SETTINGS );
		SwingUtilities.invokeAndWait( () ->
		{
			dashboard.settingsPortInput().setText( "30000" );
			dashboard.consoleArea().setText( "[Server] hello" );
			UiSettings.setLanguage( UiSettings.Language.SPANISH );
			dashboard.retranslate();
		} );
		assertEquals( "Arrancar el mundo", dashboard.primaryActionButton().getText() );
		String text = visibleText( dashboard );
		assertTrue( text.contains( "Memoria" ) && text.contains( "Ajustes" ), text );
		assertFalse( text.contains( "Settings" ), text );
		assertEquals( Page.SETTINGS, dashboard.activePage() );
		assertEquals( "30000", dashboard.settingsPortInput().getText() );
		assertEquals( "[Server] hello", dashboard.consoleArea().getText() );
	}

	@Test
	void coloursFollowTheThemeWithoutRebuildingTheWindow() throws Exception
	{
		MinecraftDashboard dashboard = open( state( Phase.OFFLINE ) );
		SwingUtilities.invokeAndWait( () -> DashboardTheme.apply( UiSettings.Theme.DARK ) );
		assertTrue( dashboard.getBackground().getRed() < 64 );
		SwingUtilities.invokeAndWait( () -> DashboardTheme.apply( UiSettings.Theme.LIGHT ) );
		assertTrue( dashboard.getBackground().getRed() > 200 );
	}

	@Test
	void nothingOverlapsNorLeavesItsBoxOnTheSmallestWindow() throws Exception
	{
		for( UiSettings.Language language : UiSettings.Language.values() )
		{
			UiSettings.setLanguage( language );
			MinecraftDashboard dashboard = open( state( Phase.ONLINE ).address( "farm.ply.gg:123" ).worlds( List.of(
					remote( "a-world-with-a-really-long-name-that-does-not-fit", Kind.SHARED_REMOTE, LIVE ),
					new ServerEntry( "invited", "Vikkavv/invited", null, Kind.INVITATION, false, null, "Vikkavv", 7L ) ) ) );
			for( Page page : Page.values() )
			{
				SwingUtilities.invokeAndWait( () ->
				{
					dashboard.showPage( page );
					dashboard.setSize( new Dimension( 1000, 640 ) );
					for( int pass = 0; pass < 3; pass++ )
						layoutDeeply( dashboard );
				} );
				assertSiblingsDoNotOverlap( dashboard, language + " " + page );
			}
		}
	}

	@Test
	void reportCarriesWhatIsNeededToHelpAndNoPaths() throws Exception
	{
		MinecraftDashboard dashboard = open( state( Phase.OFFLINE ) );
		SwingUtilities.invokeAndWait( () -> dashboard.appendActivity( "World copied to GitHub" ) );
		String report = dashboard.diagnosticsReport();
		assertTrue( report.contains( "Phase: OFFLINE" ), report );
		assertTrue( report.contains( "World copied to GitHub" ), report );
		assertFalse( report.contains( "/servers/" ), report );
	}

	// ---- Ayudas -------------------------------------------------------------

	private MinecraftDashboard open( StateBuilder builder ) throws Exception
	{
		return open( builder.build() );
	}

	private MinecraftDashboard open( State state ) throws Exception
	{
		MinecraftDashboard[] created = new MinecraftDashboard[1];
		SwingUtilities.invokeAndWait( () ->
		{
			created[0] = new MinecraftDashboard( new Recorder() );
			created[0].setState( state );
		} );
		return created[0];
	}

	private static void update( MinecraftDashboard dashboard, StateBuilder state ) throws Exception
	{
		SwingUtilities.invokeAndWait( () -> dashboard.setState( state.build() ) );
	}

	private static void show( MinecraftDashboard dashboard, Page page ) throws Exception
	{
		SwingUtilities.invokeAndWait( () -> dashboard.showPage( page ) );
	}

	private static ServerEntry remote( String name, Kind kind, World world )
	{
		return new ServerEntry( name, "Vikkavv/" + name, null, kind, false, world, null, null );
	}

	private static JMenuItem menuItem( MinecraftDashboard dashboard, ServerEntry entry, String text ) throws Exception
	{
		JPopupMenu menu = new JPopupMenu();
		SwingUtilities.invokeAndWait( () -> dashboard.fillWorldMenu( menu, entry ) );
		for( Component item : menu.getComponents() )
		{
			if( item instanceof JMenuItem option && text.equals( option.getText() ) )
				return option;
		}
		throw new AssertionError( "No esta en el menu: " + text );
	}

	private static List<String> rowButtons( MinecraftDashboard dashboard )
	{
		return visible( dashboard.worldsList(), JButton.class ).stream().map( JButton::getText ).filter( text -> !text.isEmpty() ).toList();
	}

	private static void click( Container root, String text ) throws Exception
	{
		JButton button = visible( root, JButton.class ).stream().filter( candidate -> text.equals( candidate.getText() ) )
				.findFirst().orElseThrow( () -> new AssertionError( "No se ve el boton " + text ) );
		SwingUtilities.invokeAndWait( button::doClick );
	}

	/** Todo lo que se lee ahora mismo: lo de paginas y piezas ocultas no cuenta. */
	private static String visibleText( Container root )
	{
		StringBuilder text = new StringBuilder();
		for( Component component : visible( root, Component.class ) )
		{
			if( component instanceof JLabel label )
				text.append( label.getText() ).append( '\n' );
			else if( component instanceof JButton button )
				text.append( button.getText() ).append( '\n' );
			else if( component instanceof JTextComponent area )
				text.append( area.getText() ).append( '\n' );
		}
		return text.toString();
	}

	private static <T extends Component> List<T> visible( Container root, Class<T> type )
	{
		List<T> found = new ArrayList<>();
		for( Component child : root.getComponents() )
		{
			if( !child.isVisible() )
				continue;
			if( type.isInstance( child ) )
				found.add( type.cast( child ) );
			if( child instanceof Container nested )
				found.addAll( visible( nested, type ) );
		}
		return found;
	}

	private static void layoutDeeply( Container container )
	{
		container.invalidate();
		container.doLayout();
		for( Component child : container.getComponents() )
		{
			if( child instanceof Container nested )
				layoutDeeply( nested );
		}
	}

	private static void assertSiblingsDoNotOverlap( Container parent, String where )
	{
		List<Component> shown = new ArrayList<>();
		for( Component child : parent.getComponents() )
		{
			if( child.isVisible() && child.getWidth() > 0 && child.getHeight() > 0 )
				shown.add( child );
		}
		for( int first = 0; first < shown.size(); first++ )
		{
			for( int second = first + 1; second < shown.size(); second++ )
				assertFalse( shown.get( first ).getBounds().intersects( shown.get( second ).getBounds() ),
						where + ": se pisan " + shown.get( first ) + " y " + shown.get( second ) );
		}
		for( Component child : shown )
		{
			if( child instanceof JButton button )
				assertTrue( button.getWidth() >= button.getPreferredSize().width || button instanceof view.components.NavItem
						|| button.getClass().getName().startsWith( "com.formdev" ) || button.getClass().getName().startsWith( "javax" ),
						where + ": boton cortado «" + button.getText() + "»" );
			if( child instanceof Container nested )
				assertSiblingsDoNotOverlap( nested, where );
		}
	}

	private static StateBuilder state( Phase phase )
	{
		return new StateBuilder( phase );
	}

	/** Un mundo corriente al que cada prueba le cambia solo lo suyo. */
	private static final class StateBuilder
	{
		private final Phase phase;
		private String path = "/servers/minecraft-friends";
		private String address = "";
		private String sync = "UP TO DATE";
		private String error = "";
		private List<String> players = List.of();
		private List<ServerEntry> worlds = List.of();

		private StateBuilder( Phase phase )
		{
			this.phase = phase;
		}
		private StateBuilder path( String value )
		{
			path = value;
			return this;
		}
		private StateBuilder address( String value )
		{
			address = value;
			return this;
		}
		private StateBuilder sync( String value )
		{
			sync = value;
			return this;
		}
		private StateBuilder error( String value )
		{
			error = value;
			return this;
		}
		private StateBuilder players( List<String> value )
		{
			players = value;
			return this;
		}
		private StateBuilder worlds( List<ServerEntry> value )
		{
			worlds = value;
			return this;
		}
		private State build()
		{
			return new State( true, phase, "detail", "minecraft-friends", path, null, address, "25565", "4G", "friends-vpn", "Forge",
					players, players.size(), 20, true, true, "player-one", "player-one/minecraft-friends", sync, null, error, worlds );
		}
	}

	private final class Recorder implements Actions
	{
		@Override
		public void reconnectPublicAddress()
		{
			asked.add( "reconnect" );
		}
		@Override
		public void findCopies()
		{
			asked.add( "findCopies" );
		}
		@Override
		public void goBackTo( jgit.WorldCopies.Copy copy )
		{
			asked.add( "goBackTo:" + copy.commit() );
		}
		@Override
		public void copyNow()
		{
			asked.add( "copyNow" );
		}
		@Override
		public void toggleServer()
		{
			asked.add( "toggle" );
		}
		@Override
		public void sendCommand( String command )
		{
			asked.add( "command:" + command );
		}
		@Override
		public void createRepository()
		{
			asked.add( "createRepository" );
		}
		@Override
		public void createServer()
		{
			asked.add( "create" );
		}
		@Override
		public void openServer()
		{
			asked.add( "open" );
		}
		@Override
		public void signIntoGitHub()
		{
			asked.add( "signIn" );
		}
		@Override
		public void selectServer( String path )
		{
			asked.add( "select:" + path );
		}
		@Override
		public void acceptInvitation( ServerEntry entry )
		{
			asked.add( "accept:" + entry.name() );
		}
		@Override
		public void playWorld( ServerEntry entry )
		{
			asked.add( "play:" + entry.name() );
		}
		@Override
		public void downloadWorld( ServerEntry entry )
		{
			asked.add( "download:" + entry.name() );
		}
		@Override
		public void wantToPlay( ServerEntry entry )
		{
			asked.add( "want:" + entry.name() );
		}
		@Override
		public void saveServerSettings( SettingsDraft settings )
		{
			saved = settings;
		}
	}
}
