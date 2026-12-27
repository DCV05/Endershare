package jgit;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;

import app.Log;

/**
 * Descubre TODOS los mundos de Minecraft a los que el usuario tiene acceso en
 * GitHub, sin que nadie tenga que suscribirse a mano: los repos propios, los
 * compartidos como colaborador y las invitaciones pendientes.
 *
 * <p>Que cuenta como mundo: un repo cuya raiz tiene {@code endershare.json}
 * (mundo Endershare) o, si no, {@code eula.txt}, {@code server.properties} o
 * una carpeta {@code world}; eso cubre vanilla, Forge, Fabric y NeoForge, y
 * tambien un mundo que otro peer creo sin esta app. El veredicto de cada repo
 * se guarda en memoria con su {@code pushed_at}: solo se vuelve a mirar la
 * raiz de un repo cuando ha cambiado, asi la cuota de la API no sufre aunque
 * el usuario tenga decenas de repos.</p>
 *
 * <p>Un hilo daemon refresca cada diez minutos; SCAN fuerza un refresco. Todo
 * pasa por {@code GitUtils.githubApiBase()}, de modo que los tests apuntan a
 * un GitHub falso.</p>
 */
public final class WorldDiscovery
{

	// ---- FASE 1 — Contratos ------------------------------------------------

	public static final long REFRESH_SECONDS = 600;
	static final long TICK_SECONDS = 15;

	public enum Access
	{
		OWNER, COLLABORATOR
	}

	/** Un repo que es un mundo; {@code endershare} si ya lleva el fichero de hosting. */
	public record World( String repoFullName, Access access, boolean endershare, String defaultBranch )
	{
	}

	/** Invitacion pendiente a un repo (no se puede mirar dentro hasta aceptarla). */
	public record Invitation( long id, String repoFullName, String inviter )
	{
	}

	public record Snapshot( List<World> worlds, List<Invitation> invitations, Instant at )
	{
		static Snapshot empty()
		{
			return new Snapshot( List.of(), List.of(), null );
		}

		public Optional<World> world( String repoFullName )
		{
			return worlds.stream().filter( world -> world.repoFullName().equalsIgnoreCase( repoFullName ) ).findFirst();
		}
	}

	// Veredicto de "es un mundo" por repo, valido mientras no cambie pushed_at
	private record Verdict( String pushedAt, boolean world, boolean endershare )
	{
	}

	private static final Pattern NEXT_LINK = Pattern.compile( "<([^>]+)>;\\s*rel=\"next\"" );

	private final Supplier<Boolean> sessionOpen;
	private final Runnable listener;
	private final Map<String, Verdict> verdicts = new ConcurrentHashMap<>();
	private volatile Snapshot snapshot = Snapshot.empty();
	private volatile Instant lastRefresh = null;
	private volatile boolean refreshRequested = true;
	private ScheduledExecutorService scheduler;

	/**
	 * @param sessionOpen si hay sesion de GitHub; sin ella no se consulta nada
	 * @param listener avisado tras cada refresco, desde el hilo del descubridor
	 */
	public WorldDiscovery( Supplier<Boolean> sessionOpen, Runnable listener )
	{
		this.sessionOpen = sessionOpen;
		this.listener = listener;
	}

	// ---- FASE 2 — Ciclo de vida --------------------------------------------

	public synchronized void start()
	{
		if( scheduler != null )
			return;
		scheduler = Executors.newSingleThreadScheduledExecutor( runnable ->
		{
			Thread worker = new Thread( runnable, "endershare-world-discovery" );
			worker.setDaemon( true );
			return worker;
		} );
		scheduler.scheduleAtFixedRate( this::tick, 2, TICK_SECONDS, TimeUnit.SECONDS );
	}

	public synchronized void stop()
	{
		if( scheduler != null )
		{
			scheduler.shutdownNow();
			scheduler = null;
		}
	}

	/** El siguiente tick refresca aunque no haya pasado el intervalo (boton SCAN). */
	public void refreshNow()
	{
		refreshRequested = true;
	}

	public Snapshot snapshot()
	{
		return snapshot;
	}

	/** Publico para que los tests avancen el descubridor a mano, sin temporizadores. */
	public void tick()
	{
		try
		{
			boolean due = lastRefresh == null || lastRefresh.isBefore( Instant.now().minusSeconds( REFRESH_SECONDS ) );
			if( !refreshRequested && !due )
				return;
			if( !Boolean.TRUE.equals( sessionOpen.get() ) )
			{
				// Sin sesion no hay a quien preguntar; se vacia por si acaba de cerrarse
				snapshot = Snapshot.empty();
				return;
			}
			refreshRequested = false;
			lastRefresh = Instant.now();
			snapshot = discover( TokenStore.getSavedUserData().get( "token" ) );
			if( listener != null )
				listener.run();
		}
		catch( Exception discoveryFailure )
		{
			// Un fallo de red o de la API no puede matar el hilo: el siguiente tick
			// que toque volvera a intentarlo, y la foto anterior sigue valiendo
			Log.event( "WORLD_DISCOVERY", "Fallo descubriendo mundos en GitHub", discoveryFailure );
		}
	}

	// ---- FASE 3 — Consulta a GitHub ----------------------------------------

	Snapshot discover( String token ) throws Exception
	{
		String me = TokenStore.getSavedUserData().get( "nickname" );
		List<World> worlds = new ArrayList<>();
		for( JsonNode repo : listAllRepositories( token ) )
		{
			if( repo.path( "archived" ).asBoolean( false ) )
				continue;
			String fullName = repo.path( "full_name" ).asText( null );
			if( fullName == null )
				continue;
			String defaultBranch = repo.path( "default_branch" ).asText( "main" );
			Verdict verdict = verdictFor( token, fullName, repo.path( "pushed_at" ).asText( "" ), defaultBranch );
			if( !verdict.world() )
				continue;
			boolean owner = me != null && me.equalsIgnoreCase( repo.path( "owner" ).path( "login" ).asText( "" ) );
			worlds.add( new World( fullName, owner ? Access.OWNER : Access.COLLABORATOR, verdict.endershare(), defaultBranch ) );
		}
		return new Snapshot( List.copyOf( worlds ), pendingInvitations( token ), Instant.now() );
	}

	/** Todos los repos del usuario (propios + compartidos), siguiendo la paginacion por cabecera Link. */
	private static List<JsonNode> listAllRepositories( String token ) throws Exception
	{
		List<JsonNode> repos = new ArrayList<>();
		String url = GitUtils.githubApiBase()
				+ "/user/repos?affiliation=owner,collaborator,organization_member&per_page=100&sort=pushed";
		int pages = 0;
		while( url != null && pages++ < 20 )
		{
			HttpRequest request = GitUtils.authenticatedRequest( url, token ).GET().build();
			HttpResponse<String> response = GitUtils.HTTP_CLIENT.send( request, HttpResponse.BodyHandlers.ofString() );
			if( response.statusCode() == 401 )
				TokenStore.invalidateSession();
			if( response.statusCode() != 200 )
				throw new IllegalStateException( "Repository listing failed: HTTP " + response.statusCode() );
			for( JsonNode repo : GitUtils.JSON_MAPPER.readTree( response.body() ) )
				repos.add( repo );
			url = nextPage( response.headers().firstValue( "Link" ).orElse( null ) );
		}
		return repos;
	}

	/** Visible para tests: saca la URL de la pagina siguiente de la cabecera Link de GitHub. */
	static String nextPage( String linkHeader )
	{
		String result = null;
		if( linkHeader != null )
		{
			Matcher next = NEXT_LINK.matcher( linkHeader );
			if( next.find() )
				result = next.group( 1 );
		}
		return result;
	}

	private Verdict verdictFor( String token, String fullName, String pushedAt, String defaultBranch ) throws Exception
	{
		Verdict known = verdicts.get( fullName );
		if( known != null && known.pushedAt().equals( pushedAt ) )
			return known;
		Verdict fresh = inspectRoot( token, fullName, pushedAt, defaultBranch );
		verdicts.put( fullName, fresh );
		return fresh;
	}

	/** Una sola llamada por repo: el listado de su raiz dice si es un mundo. */
	private static Verdict inspectRoot( String token, String fullName, String pushedAt, String defaultBranch ) throws Exception
	{
		String url = GitUtils.githubApiBase() + "/repos/" + HostLock.encodedRepo( fullName ) + "/contents/?ref="
				+ GitUtils.encodePathSegment( defaultBranch );
		HttpRequest request = GitUtils.authenticatedRequest( url, token ).GET().build();
		HttpResponse<String> response = GitUtils.HTTP_CLIENT.send( request, HttpResponse.BodyHandlers.ofString() );
		// 404 = repo vacio o rama inexistente: no es un mundo (todavia)
		if( response.statusCode() == 404 )
			return new Verdict( pushedAt, false, false );
		if( response.statusCode() != 200 )
			throw new IllegalStateException( "Root listing of " + fullName + " failed: HTTP " + response.statusCode() );
		return verdictFromRoot( pushedAt, GitUtils.JSON_MAPPER.readTree( response.body() ) );
	}

	/** Visible para tests: el criterio de "esto es un mundo" sobre el listado de la raiz. */
	static Verdict verdictFromRoot( String pushedAt, JsonNode rootListing )
	{
		boolean endershare = false;
		boolean serverFiles = false;
		for( JsonNode entry : rootListing )
		{
			String name = entry.path( "name" ).asText( "" );
			String type = entry.path( "type" ).asText( "" );
			if( HostLock.LOCK_FILE_PATH.equals( name ) )
				endershare = true;
			else if( "eula.txt".equals( name ) || "server.properties".equals( name )
					|| ("world".equals( name ) && "dir".equals( type )) )
				serverFiles = true;
		}
		return new Verdict( pushedAt, endershare || serverFiles, endershare );
	}

	/** Visible para tests. */
	static boolean isWorld( JsonNode rootListing )
	{
		return verdictFromRoot( "", rootListing ).world();
	}

	private static List<Invitation> pendingInvitations( String token ) throws Exception
	{
		List<Invitation> invitations = new ArrayList<>();
		String url = GitUtils.githubApiBase() + "/user/repository_invitations?per_page=100";
		HttpRequest request = GitUtils.authenticatedRequest( url, token ).GET().build();
		HttpResponse<String> response = GitUtils.HTTP_CLIENT.send( request, HttpResponse.BodyHandlers.ofString() );
		if( response.statusCode() != 200 )
			throw new IllegalStateException( "Invitation listing failed: HTTP " + response.statusCode() );
		for( JsonNode invitation : GitUtils.JSON_MAPPER.readTree( response.body() ) )
		{
			String fullName = invitation.path( "repository" ).path( "full_name" ).asText( null );
			if( fullName == null || !fullName.contains( "/" ) || invitation.path( "expired" ).asBoolean( false ) )
				continue;
			invitations.add( new Invitation( invitation.path( "id" ).asLong(), fullName,
					invitation.path( "inviter" ).path( "login" ).asText( fullName.substring( 0, fullName.indexOf( '/' ) ) ) ) );
		}
		return List.copyOf( invitations );
	}
}
