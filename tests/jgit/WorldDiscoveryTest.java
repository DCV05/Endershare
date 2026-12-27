package jgit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorldDiscoveryTest
{
	@TempDir
	Path temporaryDirectory;

	private HttpServer server;
	private String base;
	// GitHub simulado: repos (dos paginas), raices e invitaciones
	private final List<ObjectNode> repos = new ArrayList<>();
	private final Map<String, String[]> roots = new java.util.HashMap<>();
	private String invitationsBody = "[]";
	private final AtomicInteger rootListings = new AtomicInteger();

	@BeforeEach
	void startApi() throws Exception
	{
		System.setProperty( "endershare.dataDirectory", temporaryDirectory.resolve( "data" ).toString() );
		assertTrue( TokenStore.saveUserData( "DCV05", "dcv@example.test", "test-token" ) );
		server = HttpServer.create( new InetSocketAddress( "127.0.0.1", 0 ), 0 );
		server.createContext( "/", this::handle );
		server.start();
		base = "http://127.0.0.1:" + server.getAddress().getPort();
		System.setProperty( "endershare.githubApiBase", base );

		repo( "DCV05/farmland_mc", "DCV05", "2026-09-01T00:00:00Z" );
		roots.put( "DCV05/farmland_mc", new String[]{ "endershare.json", "world/", "mods/" } );
		repo( "Vikkavv/CreateAll", "Vikkavv", "2026-09-10T00:00:00Z" );
		roots.put( "Vikkavv/CreateAll", new String[]{ "eula.txt", "server.jar", "world/" } );
		repo( "DCV05/kodalogic", "DCV05", "2026-08-01T00:00:00Z" );
		roots.put( "DCV05/kodalogic", new String[]{ "README.md", "src/" } );
		repo( "DCV05/vacio", "DCV05", "2026-08-02T00:00:00Z" );
		invitationsBody = "[{\"id\":332409525,\"expired\":false,\"inviter\":{\"login\":\"Vikkavv\"},"
				+ "\"repository\":{\"full_name\":\"Vikkavv/Secreto\"}},"
				+ "{\"id\":1,\"expired\":true,\"inviter\":{\"login\":\"x\"},\"repository\":{\"full_name\":\"x/caducada\"}}]";
	}

	@AfterEach
	void stopApi()
	{
		server.stop( 0 );
		TokenStore.invalidateSession();
		System.clearProperty( "endershare.dataDirectory" );
		System.clearProperty( "endershare.githubApiBase" );
	}

	private void repo( String fullName, String owner, String pushedAt )
	{
		ObjectNode repo = GitUtils.JSON_MAPPER.createObjectNode()
				.put( "full_name", fullName )
				.put( "default_branch", "main" )
				.put( "pushed_at", pushedAt )
				.put( "archived", false );
		repo.putObject( "owner" ).put( "login", owner );
		repos.add( repo );
	}

	@Test
	void findsOwnedAndSharedWorldsAcrossPagesAndSkipsPlainRepos() throws Exception
	{
		WorldDiscovery discovery = new WorldDiscovery( () -> true, null );
		WorldDiscovery.Snapshot found = discovery.discover( "test-token" );

		List<String> names = found.worlds().stream().map( WorldDiscovery.World::repoFullName ).toList();
		assertEquals( List.of( "DCV05/farmland_mc", "Vikkavv/CreateAll" ), names );
		assertEquals( WorldDiscovery.Access.OWNER, found.world( "DCV05/farmland_mc" ).orElseThrow().access() );
		assertTrue( found.world( "DCV05/farmland_mc" ).orElseThrow().endershare() );
		assertEquals( WorldDiscovery.Access.COLLABORATOR, found.world( "Vikkavv/CreateAll" ).orElseThrow().access() );
		assertFalse( found.world( "Vikkavv/CreateAll" ).orElseThrow().endershare(), "mundo ajeno sin fichero de hosting" );
		// Un repo vacio (404 en la raiz) no es un mundo y no rompe el barrido
		assertTrue( found.world( "DCV05/vacio" ).isEmpty() );
	}

	@Test
	void listsPendingInvitationsButNotExpiredOnes() throws Exception
	{
		WorldDiscovery.Snapshot found = new WorldDiscovery( () -> true, null ).discover( "test-token" );
		assertEquals( 1, found.invitations().size() );
		WorldDiscovery.Invitation invitation = found.invitations().get( 0 );
		assertEquals( 332409525L, invitation.id() );
		assertEquals( "Vikkavv/Secreto", invitation.repoFullName() );
		assertEquals( "Vikkavv", invitation.inviter() );
	}

	@Test
	void onlyReinspectsARepoWhenItsPushDateChanges() throws Exception
	{
		WorldDiscovery discovery = new WorldDiscovery( () -> true, null );
		discovery.discover( "test-token" );
		int firstPass = rootListings.get();
		assertEquals( 4, firstPass, "una mirada a la raiz por repo" );

		discovery.discover( "test-token" );
		assertEquals( firstPass, rootListings.get(), "sin cambios no se vuelve a mirar nada" );

		repos.get( 1 ).put( "pushed_at", "2026-09-11T00:00:00Z" );
		discovery.discover( "test-token" );
		assertEquals( firstPass + 1, rootListings.get(), "solo el repo que cambio" );
	}

	@Test
	void tickRefreshesOnDemandAndTellsTheListener()
	{
		AtomicInteger told = new AtomicInteger();
		WorldDiscovery discovery = new WorldDiscovery( () -> true, told::incrementAndGet );
		discovery.tick();
		assertEquals( 1, told.get() );
		assertEquals( 2, discovery.snapshot().worlds().size() );

		// Sin pedirlo y sin haber pasado el intervalo, un tick no consulta nada
		int listings = rootListings.get();
		discovery.tick();
		assertEquals( 1, told.get() );
		assertEquals( listings, rootListings.get() );

		discovery.refreshNow();
		discovery.tick();
		assertEquals( 2, told.get() );
	}

	@Test
	void withoutASessionThereIsNothingToDiscover()
	{
		WorldDiscovery discovery = new WorldDiscovery( () -> false, null );
		discovery.tick();
		assertTrue( discovery.snapshot().worlds().isEmpty() );
		assertEquals( 0, rootListings.get() );
	}

	@Test
	void worldCriterionCoversEveryLoaderAndIgnoresPlainRepos() throws Exception
	{
		assertTrue( WorldDiscovery.isWorld( root( "eula.txt" ) ) );
		assertTrue( WorldDiscovery.isWorld( root( "server.properties", "mods/" ) ) );
		assertTrue( WorldDiscovery.isWorld( root( "world/" ) ) );
		assertTrue( WorldDiscovery.isWorld( root( "endershare.json" ) ) );
		assertFalse( WorldDiscovery.isWorld( root( "README.md", "world" ) ), "un FICHERO llamado world no cuenta" );
		assertFalse( WorldDiscovery.isWorld( root( "src/", "pom.xml" ) ) );
	}

	@Test
	void followsOnlyTheNextLinkOfTheLinkHeader()
	{
		assertEquals( "https://api.github.com/user/repos?page=2",
				WorldDiscovery.nextPage( "<https://api.github.com/user/repos?page=2>; rel=\"next\", "
						+ "<https://api.github.com/user/repos?page=5>; rel=\"last\"" ) );
		assertNull( WorldDiscovery.nextPage( "<https://api.github.com/user/repos?page=1>; rel=\"prev\"" ) );
		assertNull( WorldDiscovery.nextPage( null ) );
	}

	private static ArrayNode root( String... names )
	{
		ArrayNode listing = GitUtils.JSON_MAPPER.createArrayNode();
		for( String name : names )
		{
			boolean directory = name.endsWith( "/" );
			listing.addObject().put( "name", directory ? name.substring( 0, name.length() - 1 ) : name )
					.put( "type", directory ? "dir" : "file" );
		}
		return listing;
	}

	private void handle( HttpExchange exchange ) throws IOException
	{
		String path = exchange.getRequestURI().getPath();
		String query = exchange.getRequestURI().getQuery() == null ? "" : exchange.getRequestURI().getQuery();
		try
		{
			if( "/user/repos".equals( path ) )
			{
				// Dos paginas de dos repos: la primera anuncia la siguiente por Link
				boolean second = query.contains( "page=2" );
				ArrayNode page = GitUtils.JSON_MAPPER.createArrayNode();
				for( ObjectNode repo : repos.subList( second ? 2 : 0, second ? repos.size() : Math.min( 2, repos.size() ) ) )
					page.add( repo );
				if( !second )
					exchange.getResponseHeaders().set( "Link", "<" + base + "/user/repos?page=2&per_page=100>; rel=\"next\"" );
				respond( exchange, 200, page.toString() );
				return;
			}
			if( "/user/repository_invitations".equals( path ) )
			{
				respond( exchange, 200, invitationsBody );
				return;
			}
			if( path.startsWith( "/repos/" ) && path.endsWith( "/contents/" ) )
			{
				rootListings.incrementAndGet();
				String repo = path.substring( "/repos/".length(), path.length() - "/contents/".length() );
				String[] names = roots.get( repo );
				if( names == null )
					respond( exchange, 404, "{\"message\":\"This repository is empty.\"}" );
				else
					respond( exchange, 200, root( names ).toString() );
				return;
			}
			respond( exchange, 404, "{\"message\":\"unexpected " + path + "\"}" );
		}
		finally
		{
			exchange.close();
		}
	}

	private static void respond( HttpExchange exchange, int status, String body ) throws IOException
	{
		byte[] bytes = body.getBytes( StandardCharsets.UTF_8 );
		exchange.getResponseHeaders().set( "Content-Type", "application/json" );
		exchange.sendResponseHeaders( status, bytes.length );
		try (OutputStream out = exchange.getResponseBody())
		{
			out.write( bytes );
		}
	}
}
