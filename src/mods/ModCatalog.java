package mods;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.atomic.AtomicLong;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import static app.Texts.tr;

/**
 * Buscar y poner mods de Modrinth para una version de Minecraft y un cargador.
 *
 * <p>Un mod se pone con todo lo que necesita o no se pone: primero se descarga
 * a un lado, se comprueba que encaja con lo que ya hay y solo entonces entra en
 * la carpeta. Medio conjunto deja el juego sin arrancar.</p>
 */
public final class ModCatalog
{
	/**
	 * @param id identificador de Modrinth
	 * @param icon direccion de su imagen, o vacio
	 * @param everyone lo tiene que llevar tambien quien entra a jugar, no solo el servidor
	 */
	public record Result( String id, String title, String summary, String icon, boolean everyone )
	{
	}

	/** Como va lo que se esta poniendo; {@code percent} es de ese fichero, no del total. */
	public interface Progress
	{
		void at( String name, int percent );
	}

	private static final ObjectMapper JSON   = new ObjectMapper();
	private static final HttpClient HTTP     = HttpClient.newBuilder().connectTimeout( Duration.ofSeconds( 15 ) ).build();
	private static final Duration SILENCE    = Duration.ofSeconds( 20 );
	private static final int RESULTS         = 20;
	/** Versiones que se prueban de una libreria hasta dar con la que piden. */
	private static final int VERSIONS_TRIED  = 15;
	/** Lo pone el juego o el cargador, no la carpeta de mods. */
	private static final Set<String> BUILT_IN = Set.of( "minecraft", "java", "fabricloader", "fabric-loader", "quilt_loader" );

	private final String minecraft;
	private final String loader;

	public ModCatalog( String minecraftVersion, String loaderName )
	{
		minecraft = minecraftVersion;
		loader    = loaderName.toLowerCase();
	}

	private static String base()
	{
		return System.getProperty( "endershare.modrinthBase", "https://api.modrinth.com/v2" );
	}

	// ---- FASE 1 — Buscar ---------------------------------------------------

	/** @param forWorld los que hacen algo en el servidor; si no, los que hacen algo en el juego de uno */
	public List<Result> search( String text, boolean forWorld ) throws IOException
	{
		String side   = forWorld ? "server_side" : "client_side";
		String facets = "[[\"project_type:mod\"],[\"categories:" + loader + "\"],[\"versions:" + minecraft + "\"],[\"" + side + ":required\",\"" + side
				+ ":optional\"]]";
		List<Result> results      = new ArrayList<>();
		JsonNode hits             = get( "/search?limit=" + RESULTS + "&query=" + encode( text ) + "&facets=" + encode( facets ) ).path( "hits" );
		Map<String, String> icons = originalIcons( hits );
		for( JsonNode hit : hits )
			results.add( new Result( hit.path( "project_id" ).asText(), hit.path( "title" ).asText(), hit.path( "description" ).asText(),
					icons.getOrDefault( hit.path( "project_id" ).asText(), "" ),
					"required".equals( hit.path( "client_side" ).asText() ) && "required".equals( hit.path( "server_side" ).asText() ) ) );
		return results;
	}

	/** La busqueda da las imagenes en WebP, que Java no abre; la original de cada proyecto suele ser PNG. */
	private static Map<String, String> originalIcons( JsonNode hits ) throws IOException
	{
		List<String> ids = new ArrayList<>();
		hits.forEach( hit -> ids.add( hit.path( "project_id" ).asText() ) );
		Map<String, String> icons = new LinkedHashMap<>();
		JsonNode projects         = ids.isEmpty() ? null : getOrNull( "/projects?ids=" + encode( JSON.writeValueAsString( ids ) ) );
		if( projects != null )
			projects.forEach( project -> icons.put( project.path( "id" ).asText(),
					project.path( "raw_icon_url" ).asText( project.path( "icon_url" ).asText( "" ) ) ) );
		return icons;
	}

	/** La pagina de un mod puesto; si Modrinth no conoce ese fichero, la busqueda por su nombre. */
	public static String pageOf( ModFolder.Installed installed )
	{
		String page = "https://modrinth.com/mods?q=" + encode( installed.mod().name() );
		try
		{
			JsonNode known = getOrNull( "/version_file/" + sha512( installed.file() ) + "?algorithm=sha512" );
			if( known != null )
				page = pageOf( known.path( "project_id" ).asText() );
		}
		catch( IOException offline )
		{
			// Queda la busqueda
		}
		return page;
	}

	public static String pageOf( String projectId )
	{
		return "https://modrinth.com/project/" + encode( projectId );
	}

	/** CurseForge no deja preguntarle sin clave: se abre su busqueda con el nombre puesto. */
	public static String curseForge( String name )
	{
		return "https://www.curseforge.com/minecraft/search?class=mc-mods&search=" + encode( name );
	}

	/**
	 * Los que tienen una version definitiva mas nueva para este Minecraft. Los que
	 * otro mod usa no salen: suben con quien los necesita, que pide una concreta.
	 */
	public Set<Path> outdated( List<ModFolder.Installed> installed ) throws IOException
	{
		Set<String> needed = new HashSet<>();
		installed.forEach( other -> needed.addAll( other.mod().depends().keySet() ) );
		Map<String, Path> byHash = new LinkedHashMap<>();
		for( ModFolder.Installed one : installed )
		{
			if( one.enabled() && one.mod().provides().keySet().stream().noneMatch( needed::contains ) )
				byHash.put( sha512( one.file() ), one.file() );
		}
		Set<Path> result = new HashSet<>();
		if( byHash.isEmpty() )
			return result;
		String question = JSON.writeValueAsString( Map.of( "hashes", byHash.keySet(), "algorithm", "sha512", "loaders", List.of( loader ),
				"game_versions", List.of( minecraft ) ) );
		HttpResponse<byte[]> response = send( request( URI.create( base() + "/version_files/update" ) ).header( "Content-Type", "application/json" )
				.POST( HttpRequest.BodyPublishers.ofString( question ) ).build(), HttpResponse.BodyHandlers.ofByteArray() );
		if( response.statusCode() != 200 )
			return result;
		JSON.readTree( response.body() ).fields().forEachRemaining( answer ->
		{
			JsonNode latest = answer.getValue();
			boolean same    = false;
			for( JsonNode file : latest.path( "files" ) )
				same |= answer.getKey().equalsIgnoreCase( file.path( "hashes" ).path( "sha512" ).asText() );
			if( !same && "release".equals( latest.path( "version_type" ).asText() ) && byHash.containsKey( answer.getKey() ) )
				result.add( byHash.get( answer.getKey() ) );
		} );
		return result;
	}

	// ---- FASE 2 — Poner y actualizar ----------------------------------------

	/** Pone el mod y lo que le falte. @return los nombres de lo que ha entrado */
	public List<String> install( String projectId, ModFolder folder, Progress progress ) throws IOException
	{
		return bring( projectId, folder, null, progress );
	}

	/** Cambia un mod por su ultima version. @return falso si ya era la ultima */
	public boolean update( ModFolder.Installed installed, ModFolder folder, Progress progress ) throws IOException
	{
		JsonNode current = getOrNull( "/version_file/" + sha512( installed.file() ) + "?algorithm=sha512" );
		if( current == null )
			throw new ModException( tr( "This mod is not on Modrinth, so it cannot be updated from here." ) );
		List<JsonNode> versions = versions( current.path( "project_id" ).asText() );
		if( versions.isEmpty() || versions.getFirst().path( "id" ).asText().equals( current.path( "id" ).asText() ) )
			return false;
		bring( current.path( "project_id" ).asText(), folder, installed, progress );
		return true;
	}

	private List<String> bring( String projectId, ModFolder folder, ModFolder.Installed replaced, Progress progress ) throws IOException
	{
		Path workshop = Files.createTempDirectory( "endershare-mods" );
		try
		{
			// S1: lo que se queda en la carpeta
			List<ModFolder.Installed> staying = folder.list().stream()
					.filter( other -> other.enabled() && (replaced == null || !other.file().equals( replaced.file() )) ).toList();
			Map<String, String> present       = new LinkedHashMap<>( ModFolder.provided( staying ) );
			Map<Path, ModJar> incoming        = new LinkedHashMap<>();

			// S2: el mod y lo que le falte, con lo suyo a su vez
			fetch( projectId, Map.of(), workshop, present, incoming, new HashSet<>(), progress );
			if( incoming.isEmpty() )
				throw new ModException( tr( "There is no version of this mod for Minecraft {0}.", minecraft ) );
			if( replaced == null )
			{
				ModJar wanted = incoming.values().iterator().next();
				// Tambien si esta apagado: con dos ficheros del mismo mod el juego no arranca al encenderlo
				if( folder.list().stream().anyMatch( other -> other.mod().id().equals( wanted.id() ) ) )
					throw new ModException( tr( "{0} is already there.", wanted.name() ) );
			}

			// S3: ¿encaja todo con todo?
			List<ModJar> together = new ArrayList<>( incoming.values() );
			staying.forEach( other -> together.add( other.mod() ) );
			List<ModJar> before = new ArrayList<>( staying.stream().map( ModFolder.Installed::mod ).toList() );
			if( replaced != null )
				before.add( replaced.mod() );
			// Lo que ya venia mal de antes no es culpa de este cambio, y no lo impide
			List<String> problems = problems( together );
			problems.removeAll( problems( before ) );
			if( !problems.isEmpty() )
				throw new ModException( problems.getFirst() );

			// S4: entra
			folder.swap( incoming.keySet(), replaced );
			return incoming.values().stream().map( ModJar::name ).toList();
		}
		finally
		{
			clean( workshop );
		}
	}

	/**
	 * Baja un proyecto en la version mas nueva que acepte quien lo pide.
	 *
	 * @param asked lo que pide quien lo necesita: id -> rangos; vacio para el mod elegido
	 */
	private void fetch( String projectId, Map<String, List<String>> asked, Path workshop, Map<String, String> present,
			Map<Path, ModJar> incoming, Set<String> visited, Progress progress ) throws IOException
	{
		if( !visited.add( projectId ) )
			return;
		int tried = 0;
		for( JsonNode version : versions( projectId ) )
		{
			if( tried++ == VERSIONS_TRIED )
				break;
			Path file  = download( version, workshop, progress );
			ModJar mod = ModJar.read( file );
			if( !accepted( mod.provides(), asked ) )
			{
				Files.deleteIfExists( file );
				continue;
			}
			incoming.put( file, mod );
			present.putAll( mod.provides() );

			// Lo que el jar dice que le falta. En Forge no se lee, y manda la ficha de Modrinth
			boolean known   = !mod.depends().isEmpty();
			boolean missing = mod.depends().keySet().stream().anyMatch( id -> !BUILT_IN.contains( id ) && !present.containsKey( id ) );
			if( known && !missing )
				return;
			for( JsonNode dependency : version.path( "dependencies" ) )
			{
				if( "required".equals( dependency.path( "dependency_type" ).asText() ) && dependency.hasNonNull( "project_id" ) )
				{
					if( known && mod.depends().keySet().stream().allMatch( id -> BUILT_IN.contains( id ) || present.containsKey( id ) ) )
						break;
					fetch( dependency.path( "project_id" ).asText(), mod.depends(), workshop, present, incoming, visited, progress );
				}
			}
			return;
		}
	}

	private static boolean accepted( Map<String, String> provides, Map<String, List<String>> asked )
	{
		return provides.entrySet().stream().allMatch( offer -> fits( asked.get( offer.getKey() ), offer.getValue() ) );
	}

	private static boolean fits( List<String> ranges, String version )
	{
		return ranges == null || ranges.stream().anyMatch( range -> VersionRange.accepts( range, version ) );
	}

	/** Lo que impide que esos mods arranquen juntos, contado para la persona. */
	private static List<String> problems( List<ModJar> together )
	{
		List<String> result     = new ArrayList<>();
		Map<String, String> all = new LinkedHashMap<>();
		together.forEach( mod -> all.putAll( mod.provides() ) );
		for( ModJar mod : together )
		{
			for( Map.Entry<String, List<String>> need : mod.depends().entrySet() )
			{
				String id = need.getKey();
				if( BUILT_IN.contains( id ) )
					continue;
				if( !all.containsKey( id ) )
					result.add( tr( "{0} needs {1}, and it could not be found.", mod.name(), id ) );
				else if( !fits( need.getValue(), all.get( id ) ) )
					result.add( tr( "{0} needs another version of {1}. Nothing was changed.", mod.name(), id ) );
			}
			for( Map.Entry<String, List<String>> enemy : mod.breaks().entrySet() )
			{
				if( all.containsKey( enemy.getKey() ) && fits( enemy.getValue(), all.get( enemy.getKey() ) ) )
					result.add( tr( "{0} does not work together with {1}. Nothing was changed.", mod.name(), enemy.getKey() ) );
			}
		}
		return result;
	}

	// ---- FASE 3 — Modrinth ---------------------------------------------------

	/** De la mas nueva a la mas vieja; las de prueba, detras de las definitivas. */
	private List<JsonNode> versions( String projectId ) throws IOException
	{
		List<JsonNode> stable = new ArrayList<>();
		List<JsonNode> early  = new ArrayList<>();
		String query          = "?loaders=" + encode( "[\"" + loader + "\"]" ) + "&game_versions=" + encode( "[\"" + minecraft + "\"]" );
		for( JsonNode version : get( "/project/" + encode( projectId ) + "/version" + query ) )
			("release".equals( version.path( "version_type" ).asText() ) ? stable : early).add( version );
		stable.addAll( early );
		return stable;
	}

	private static Path download( JsonNode version, Path workshop, Progress progress ) throws IOException
	{
		JsonNode chosen = version.path( "files" ).path( 0 );
		for( JsonNode file : version.path( "files" ) )
		{
			if( file.path( "primary" ).asBoolean() )
				chosen = file;
		}
		// El nombre viene de fuera: solo el ultimo tramo, que no pueda salir de la carpeta
		String name = Path.of( chosen.path( "filename" ).asText().replace( '\\', '/' ) ).getFileName().toString();
		if( !name.endsWith( ".jar" ) )
			throw new ModException( tr( "This mod does not come as a normal mod file." ) );
		Path target = workshop.resolve( name );
		HttpResponse<InputStream> response = send( request( URI.create( chosen.path( "url" ).asText() ) ).build(), HttpResponse.BodyHandlers.ofInputStream() );
		// Una conexion que se queda muda no da error: sin esto la descarga esperaria para siempre
		AtomicLong lastPiece = new AtomicLong( System.nanoTime() );
		Timer watchdog       = new Timer( "endershare-mod-download", true );
		try (InputStream from = response.body(); OutputStream to = Files.newOutputStream( target ))
		{
			watchdog.schedule( new TimerTask()
			{
				@Override
				public void run()
				{
					if( System.nanoTime() - lastPiece.get() < SILENCE.toNanos() )
						return;
					try
					{
						from.close();
					}
					catch( IOException alreadyClosed )
					{
						// Es lo que se buscaba
					}
				}
			}, 1_000, 1_000 );
			long total    = Math.max( 1, response.headers().firstValueAsLong( "Content-Length" ).orElse( chosen.path( "size" ).asLong( 1 ) ) );
			long received = 0;
			byte[] piece  = new byte[64 * 1024];
			for( int read = from.read( piece ); read > 0; read = from.read( piece ) )
			{
				to.write( piece, 0, read );
				received += read;
				lastPiece.set( System.nanoTime() );
				progress.at( name, (int) Math.min( 100, received * 100 / total ) );
			}
		}
		catch( IOException cut )
		{
			throw new ModException( tr( "The mod did not download properly. Try again." ), cut );
		}
		finally
		{
			watchdog.cancel();
		}
		if( response.statusCode() != 200 || !sha512( target ).equalsIgnoreCase( chosen.path( "hashes" ).path( "sha512" ).asText() ) )
			throw new ModException( tr( "The mod did not download properly. Try again." ) );
		return target;
	}

	private static JsonNode get( String path ) throws IOException
	{
		JsonNode answer = getOrNull( path );
		if( answer == null )
			throw new ModException( tr( "Modrinth did not answer. Try again in a moment." ) );
		return answer;
	}

	private static JsonNode getOrNull( String path ) throws IOException
	{
		HttpResponse<byte[]> response = send( request( URI.create( base() + path ) ).build(), HttpResponse.BodyHandlers.ofByteArray() );
		return response.statusCode() == 200 ? JSON.readTree( response.body() ) : null;
	}

	private static HttpRequest.Builder request( URI address )
	{
		return HttpRequest.newBuilder( address ).timeout( Duration.ofMinutes( 2 ) )
				.header( "User-Agent", "DCV05/Endershare/" + app.UpdateChecker.currentVersion() );
	}

	private static <T> HttpResponse<T> send( HttpRequest request, HttpResponse.BodyHandler<T> body ) throws IOException
	{
		try
		{
			return HTTP.send( request, body );
		}
		catch( InterruptedException interrupted )
		{
			Thread.currentThread().interrupt();
			throw new IOException( interrupted );
		}
		catch( IOException offline )
		{
			throw new ModException( tr( "Modrinth did not answer. Try again in a moment." ), offline );
		}
	}

	private static String encode( String value )
	{
		return URLEncoder.encode( value, StandardCharsets.UTF_8 );
	}

	private static String sha512( Path file ) throws IOException
	{
		try
		{
			return HexFormat.of().formatHex( MessageDigest.getInstance( "SHA-512" ).digest( Files.readAllBytes( file ) ) );
		}
		catch( java.security.NoSuchAlgorithmException impossible )
		{
			throw new IllegalStateException( impossible );
		}
	}

	private static void clean( Path workshop )
	{
		try (var left = Files.list( workshop ))
		{
			for( Path file : left.toList() )
				Files.deleteIfExists( file );
			Files.deleteIfExists( workshop );
		}
		catch( IOException leftovers )
		{
			// Es la carpeta temporal del sistema: ya la limpiara el
		}
	}
}
