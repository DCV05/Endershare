package e2e;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * GitHub falso para los tests E2E: implementa, con la misma semantica que la
 * API real, los unicos endpoints que la app usa para el hosting — el fichero
 * {@code endershare.json} por Contents API en la rama por defecto, con el
 * check de sha que hace atomico el arbitraje.
 *
 * <p>Con esto, el flujo completo host/invitado se prueba en cada push del CI
 * sin red, sin cuenta y sin cuota: la app apunta aqui via la system property
 * {@code endershare.githubApiBase} que ya existe para tests.</p>
 */
public final class MockGitHub implements AutoCloseable
{

	// ---- FASE 1 — Estado por repositorio -----------------------------------

	private static final ObjectMapper JSON = new ObjectMapper();

	private static final class RepoState
	{
		final String defaultBranch = "main";
		String lockContentBase64;
		String lockSha;
		int shaCounter;
		// El aviso de las versiones hasta la 1.8.5: otra rama, otro fichero, con latidos
		boolean oldBranchExists;
		String oldLockContentBase64;
		String oldLockSha;
		java.time.Instant oldLockWrittenAt;
	}

	/** Donde lo buscan las versiones viejas. Literal a proposito: su codigo ya no puede cambiar. */
	private static final String OLD_LOCK_FILE = "contents/p2pmss/host-lock.json";

	/** Para probar un GitHub que contesta a unas cosas y a otras no. */
	public volatile boolean commitsAreDown;

	private final Map<String, RepoState> repositories = new HashMap<>();
	private final HttpServer server;

	private MockGitHub( HttpServer server )
	{
		this.server = server;
	}

	public static MockGitHub start() throws IOException
	{
		HttpServer server = HttpServer.create( new InetSocketAddress( "127.0.0.1", 0 ), 0 );
		MockGitHub github = new MockGitHub( server );
		server.createContext( "/", github::handle );
		server.start();
		return github;
	}

	public String baseUrl()
	{
		return "http://127.0.0.1:" + server.getAddress().getPort();
	}

	public synchronized void registerRepository( String repoFullName )
	{
		repositories.put( repoFullName, new RepoState() );
	}

	/** Para asserts: el JSON del fichero de hosting tal y como lo veria un peer. */
	public synchronized JsonNode currentLease( String repoFullName ) throws IOException
	{
		RepoState repo = repositories.get( repoFullName );
		if( repo == null || repo.lockContentBase64 == null )
			return null;
		byte[] decoded = java.util.Base64.getDecoder().decode( repo.lockContentBase64.replace( "\n", "" ) );
		return JSON.readTree( new String( decoded, StandardCharsets.UTF_8 ) );
	}

	/** Lo que escribe una 1.8.5 al abrir el mundo y en cada latido. */
	public synchronized void oldVersionOpens( String repoFullName, String nickname, java.time.Duration ago )
	{
		leaveOldNotice( repoFullName, "{\"host_nickname\":\"" + nickname + "\",\"machine\":\"pc\",\"started_at\":\"2026-12-30T15:09:32Z\","
				+ "\"lease_seconds\":900,\"tunnel_address\":\"old.craft.ply.gg\",\"minecraft_version\":\"1.19\"}" );
		repositories.get( repoFullName ).oldLockWrittenAt = java.time.Instant.now().minus( ago );
	}

	public synchronized void leaveOldNotice( String repoFullName, String lease )
	{
		RepoState repo = repositories.get( repoFullName );
		repo.oldBranchExists = true;
		repo.oldLockContentBase64 = java.util.Base64.getEncoder().encodeToString( lease.getBytes( StandardCharsets.UTF_8 ) );
		repo.oldLockSha = "old-sha-" + (++repo.shaCounter);
		repo.oldLockWrittenAt = java.time.Instant.now();
	}

	/** Lo que leeria una version vieja, o {@code null} si para ella el mundo esta libre. */
	public synchronized JsonNode seenByOldVersions( String repoFullName ) throws IOException
	{
		RepoState repo = repositories.get( repoFullName );
		return repo.oldLockContentBase64 == null ? null
				: JSON.readTree( java.util.Base64.getDecoder().decode( repo.oldLockContentBase64 ) );
	}

	@Override
	public void close()
	{
		server.stop( 0 );
	}

	// ---- FASE 2 — Enrutado -------------------------------------------------

	private synchronized void handle( HttpExchange exchange ) throws IOException
	{
		try
		{
			String path = exchange.getRequestURI().getPath();
			String method = exchange.getRequestMethod();
			if( !path.startsWith( "/repos/" ) )
			{
				respond( exchange, 404, "{\"message\":\"Not Found\"}" );
				return;
			}
			String[] parts = path.substring( "/repos/".length() ).split( "/", 3 );
			if( parts.length < 2 )
			{
				respond( exchange, 404, "{\"message\":\"Not Found\"}" );
				return;
			}
			String repoName = parts[0] + "/" + parts[1];
			RepoState repo = repositories.get( repoName );
			if( repo == null )
			{
				respond( exchange, 404, "{\"message\":\"Not Found\"}" );
				return;
			}
			String rest = parts.length == 3 ? parts[2] : "";

			if( rest.isEmpty() && "GET".equals( method ) )
			{
				respond( exchange, 200, "{\"default_branch\":\"" + repo.defaultBranch + "\"}" );
			}
			else if( ("contents/" + jgit.HostLock.LOCK_FILE_PATH).equals( rest ) )
			{
				handleLockContents( exchange, method, repo );
			}
			else if( OLD_LOCK_FILE.equals( rest ) )
			{
				handleOldLock( exchange, method, repo );
			}
			else if( "commits".equals( rest ) && commitsAreDown )
			{
				respond( exchange, 503, "{}" );
			}
			else if( "commits".equals( rest ) && repo.oldLockContentBase64 != null )
			{
				respond( exchange, 200, "[{\"commit\":{\"committer\":{\"date\":\"" + repo.oldLockWrittenAt + "\"}}}]" );
			}
			else if( "git/ref/heads/host-lock".equals( rest ) || ("git/ref/heads/" + repo.defaultBranch).equals( rest ) )
			{
				boolean exists = rest.endsWith( repo.defaultBranch ) || repo.oldBranchExists;
				respond( exchange, exists ? 200 : 404, "{\"object\":{\"sha\":\"tip\"}}" );
			}
			else if( "git/refs".equals( rest ) && "POST".equals( method ) )
			{
				repo.oldBranchExists = true;
				respond( exchange, 201, "{}" );
			}
			else if( "releases/latest".equals( rest ) && "GET".equals( method ) )
			{
				respond( exchange, 404, "{\"message\":\"Not Found\"}" );
			}
			else
			{
				respond( exchange, 404, "{\"message\":\"Not Found\"}" );
			}
		}
		finally
		{
			exchange.close();
		}
	}

	// ---- FASE 3 — Contents API del lock con semantica de sha ---------------

	private void handleLockContents( HttpExchange exchange, String method, RepoState repo ) throws IOException
	{
		switch( method )
		{
			case "GET" ->
			{
				if( repo.lockContentBase64 == null )
					respond( exchange, 404, "{\"message\":\"Not Found\"}" );
				else
				{
					ObjectNode file = JSON.createObjectNode()
							.put( "sha", repo.lockSha )
							.put( "content", repo.lockContentBase64 );
					respond( exchange, 200, file.toString() );
				}
			}
			case "PUT" ->
			{
				JsonNode body = JSON.readTree( exchange.getRequestBody() );
				String expectedSha = body.path( "sha" ).asText( null );
				// El check de sha ES el arbitraje: pisar sin el sha correcto se
				// rechaza igual que en la API real
				if( repo.lockContentBase64 != null && expectedSha == null )
				{
					respond( exchange, 422, "{\"message\":\"sha required\"}" );
					return;
				}
				if( repo.lockContentBase64 != null && !repo.lockSha.equals( expectedSha ) )
				{
					respond( exchange, 409, "{\"message\":\"sha mismatch\"}" );
					return;
				}
				boolean creation = repo.lockContentBase64 == null;
				repo.lockContentBase64 = body.path( "content" ).asText( "" );
				repo.lockSha = "lock-sha-" + (++repo.shaCounter);
				respond( exchange, creation ? 201 : 200, "{\"content\":{\"sha\":\"" + repo.lockSha + "\"}}" );
			}
			default -> respond( exchange, 404, "{\"message\":\"Not Found\"}" );
		}
	}

	private void handleOldLock( HttpExchange exchange, String method, RepoState repo ) throws IOException
	{
		if( "GET".equals( method ) )
		{
			if( repo.oldLockContentBase64 == null )
				respond( exchange, 404, "{\"message\":\"Not Found\"}" );
			else
				respond( exchange, 200, JSON.createObjectNode().put( "sha", repo.oldLockSha )
						.put( "content", repo.oldLockContentBase64 ).toString() );
			return;
		}
		JsonNode body = JSON.readTree( exchange.getRequestBody() );
		boolean rightBranch = repo.oldBranchExists && "host-lock".equals( body.path( "branch" ).asText() );
		boolean rightSha = repo.oldLockSha == null || repo.oldLockSha.equals( body.path( "sha" ).asText( null ) );
		if( !rightBranch || !rightSha )
		{
			respond( exchange, rightBranch ? 409 : 404, "{\"message\":\"sha or branch\"}" );
			return;
		}
		boolean deleted = "DELETE".equals( method );
		repo.oldLockContentBase64 = deleted ? null : body.path( "content" ).asText();
		repo.oldLockSha = deleted ? null : "old-sha-" + (++repo.shaCounter);
		repo.oldLockWrittenAt = java.time.Instant.now();
		respond( exchange, 200, "{}" );
	}

	private static void respond( HttpExchange exchange, int status, String body ) throws IOException
	{
		byte[] bytes = body.getBytes( StandardCharsets.UTF_8 );
		exchange.getResponseHeaders().set( "Content-Type", "application/json" );
		exchange.sendResponseHeaders( status, bytes.length );
		exchange.getResponseBody().write( bytes );
	}
}
