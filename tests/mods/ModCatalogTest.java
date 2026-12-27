package mods;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpServer;

/** Un Modrinth de mentira con lo que hace falta: proyectos, versiones y sus jars. */
class ModCatalogTest
{
	@TempDir
	Path temp;

	private HttpServer modrinth;
	private final Map<String, List<String>> versions = new LinkedHashMap<>();
	private final Map<String, byte[]> jars           = new LinkedHashMap<>();
	private final List<String> questions             = new ArrayList<>();
	private final List<Integer> seen                 = new ArrayList<>();
	private ModFolder folder;
	private ModCatalog catalog;

	@BeforeEach
	void start() throws Exception
	{
		modrinth = HttpServer.create( new InetSocketAddress( "127.0.0.1", 0 ), 0 );
		modrinth.createContext( "/", exchange ->
		{
			String path = exchange.getRequestURI().getPath();
			questions.add( URLDecoder.decode( exchange.getRequestURI().toString(), StandardCharsets.UTF_8 ) );
			byte[] answer = null;
			if( path.startsWith( "/jar/" ) )
				answer = jars.get( path.substring( 5 ) );
			else if( path.endsWith( "/version" ) )
				answer = ("[" + String.join( ",", versions.getOrDefault( path.split( "/" )[2], List.of() ) ) + "]").getBytes( StandardCharsets.UTF_8 );
			else if( path.equals( "/search" ) )
				answer = """
						{"hits":[{"project_id":"map","title":"Map","description":"A map","client_side":"required","server_side":"optional"},
						{"project_id":"blocks","title":"Blocks","description":"More","client_side":"required","server_side":"required"}]}
						""".getBytes( StandardCharsets.UTF_8 );
			exchange.sendResponseHeaders( answer == null ? 404 : 200, answer == null ? -1 : answer.length );
			if( answer != null )
				exchange.getResponseBody().write( answer );
			exchange.close();
		} );
		modrinth.start();
		System.setProperty( "endershare.modrinthBase", address() );
		folder  = new ModFolder( temp.resolve( "mods" ) );
		catalog = new ModCatalog( "1.19", "Fabric" );
	}

	@AfterEach
	void stop()
	{
		System.clearProperty( "endershare.modrinthBase" );
		modrinth.stop( 0 );
	}

	@Test
	void bringsTheLibraryVersionTheModAcceptsNotTheNewest() throws Exception
	{
		publish( "inventory", "inventory", "1.9.4", "\"lib\":\">=2.0.4 <3.0.0\"", "library" );
		publish( "library", "lib", "4.0.2", "", null );
		publish( "library", "lib", "2.0.7", "", null );

		catalog.install( "inventory", folder, ( name, percent ) -> seen.add( percent ) );

		assertEquals( List.of( "inventory 1.9.4", "lib 2.0.7" ), installed() );
		assertEquals( 100, seen.getLast() );
	}

	@Test
	void leavesTheFolderAsItWasWhenSomethingItNeedsIsMissing() throws Exception
	{
		publish( "map", "map", "1.0", "\"lost\":\"*\"", null );

		assertThrows( IOException.class, () -> catalog.install( "map", folder, ( name, percent ) -> seen.add( percent ) ) );

		assertEquals( List.of(), installed() );
	}

	@Test
	void doesNotTouchTheFolderWhenTheDownloadIsNotWhatModrinthSays() throws Exception
	{
		publish( "map", "map", "1.0", "", null );
		jars.replaceAll( ( name, content ) -> jar( "other", "6.6.6", "" ) );

		assertThrows( IOException.class, () -> catalog.install( "map", folder, ( name, percent ) -> seen.add( percent ) ) );

		assertEquals( List.of(), installed() );
	}

	@Test
	void doesNotAddTwiceTheSameMod() throws Exception
	{
		publish( "map", "map", "1.0", "", null );
		catalog.install( "map", folder, ( name, percent ) -> seen.add( percent ) );

		assertThrows( IOException.class, () -> catalog.install( "map", folder, ( name, percent ) -> seen.add( percent ) ) );

		assertEquals( List.of( "map 1.0" ), installed() );
	}

	@Test
	void aModAnotherOneNeedsCannotBeTurnedOffNorRemoved() throws Exception
	{
		publish( "inventory", "inventory", "1.9.4", "\"lib\":\"2.x\"", "library" );
		publish( "library", "lib", "2.0.7", "", null );
		catalog.install( "inventory", folder, ( name, percent ) -> seen.add( percent ) );
		ModFolder.Installed library = folder.list().stream().filter( one -> one.mod().id().equals( "lib" ) ).findFirst().orElseThrow();

		assertThrows( IOException.class, () -> folder.setEnabled( library, false ) );
		assertThrows( IOException.class, () -> folder.remove( library ) );

		// Apagado quien la necesita, ya se puede
		ModFolder.Installed inventory = folder.list().stream().filter( one -> one.mod().id().equals( "inventory" ) ).findFirst().orElseThrow();
		folder.setEnabled( inventory, false );
		folder.setEnabled( library, false );
		assertTrue( folder.list().stream().noneMatch( ModFolder.Installed::enabled ) );

		// Y encender el mod sin su libreria dejaria el juego sin arrancar
		ModFolder.Installed off = folder.list().stream().filter( one -> one.mod().id().equals( "inventory" ) ).findFirst().orElseThrow();
		assertThrows( ModException.class, () -> folder.setEnabled( off, true ) );
	}

	@Test
	void putsBackTheOldVersionWhenTheNewOneCannotEnter() throws Exception
	{
		publish( "map", "map", "1.0", "", null );
		catalog.install( "map", folder, ( name, percent ) -> seen.add( percent ) );
		ModFolder.Installed old = folder.list().getFirst();
		Path fresh              = Files.write( temp.resolve( "map-2.0.jar" ), jar( "map", "2.0", "" ) );

		assertThrows( IOException.class, () -> folder.swap( List.of( fresh, temp.resolve( "not-there.jar" ) ), old ) );

		assertEquals( List.of( "map 1.0" ), installed() );
	}

	@Test
	void somethingAlreadyWrongInTheFolderDoesNotStopAnotherMod() throws Exception
	{
		Files.createDirectories( folder.path() );
		Files.write( folder.path().resolve( "broken.jar" ), jar( "broken", "1.0", "\"never\":\"*\"" ) );
		publish( "map", "map", "1.0", "", null );

		catalog.install( "map", folder, ( name, percent ) -> seen.add( percent ) );

		assertEquals( List.of( "broken 1.0", "map 1.0" ), installed() );
	}

	@Test
	void withoutInternetItSaysSoInPlainWords()
	{
		System.setProperty( "endershare.modrinthBase", "http://127.0.0.1:1" );

		ModException failure = assertThrows( ModException.class, () -> catalog.search( "map", false ) );

		assertFalse( failure.getMessage().contains( "127.0.0.1" ), failure.getMessage() );
	}

	@Test
	void aFileThatIsNotAModShowsWithItsNameInsteadOfFailing() throws Exception
	{
		Files.createDirectories( folder.path() );
		Files.writeString( folder.path().resolve( "strange.jar" ), "not a zip" );

		assertEquals( List.of( "strange " ), installed() );
	}

	@Test
	void tellsWhichModsEveryPlayerHasToCarry() throws Exception
	{
		List<ModCatalog.Result> results = catalog.search( "map", true );

		assertEquals( List.of( false, true ), results.stream().map( ModCatalog.Result::everyone ).toList() );
		assertTrue( questions.getFirst().contains( "versions:1.19" ) && questions.getFirst().contains( "categories:fabric" ) );
	}

	@Test
	void readsTheRangesOfFabric()
	{
		assertTrue( VersionRange.accepts( ">=1.9.2+kotlin.1.8.10", "1.14.4+kotlin.2.5.0" ) );
		assertTrue( VersionRange.accepts( "0.13.x", "0.13.0" ) );
		assertFalse( VersionRange.accepts( "0.13.x", "0.14.0" ) );
		assertFalse( VersionRange.accepts( ">=2.0.4 <3.0.0", "4.0.2" ) );
		assertFalse( VersionRange.accepts( "<6.0.306-alpha", "6.0.400" ) );
		assertTrue( VersionRange.accepts( "~1.19", "1.19.2" ) );
		assertFalse( VersionRange.accepts( "~1.19", "1.20" ) );
		assertTrue( VersionRange.accepts( "something odd", "1.0" ) );
	}

	// ---- Ayudas ---------------------------------------------------------------

	private List<String> installed()
	{
		return folder.list().stream().map( one -> one.mod().id() + " " + one.mod().version() ).toList();
	}

	private String address()
	{
		return "http://127.0.0.1:" + modrinth.getAddress().getPort();
	}

	/** De la mas nueva a la mas vieja, como las da Modrinth. */
	private void publish( String project, String id, String version, String depends, String needsProject ) throws Exception
	{
		byte[] content = jar( id, version, depends );
		String name    = id + "-" + version + ".jar";
		jars.put( name, content );
		String hash = HexFormat.of().formatHex( MessageDigest.getInstance( "SHA-512" ).digest( content ) );
		String need = needsProject == null ? "" : "{\"dependency_type\":\"required\",\"project_id\":\"" + needsProject + "\"}";
		versions.computeIfAbsent( project, unused -> new ArrayList<>() )
				.add( "{\"id\":\"" + name + "\",\"project_id\":\"" + project + "\",\"version_type\":\"release\",\"dependencies\":[" + need
						+ "],\"files\":[{\"primary\":true,\"filename\":\"" + name + "\",\"url\":\"" + address() + "/jar/" + name
						+ "\",\"hashes\":{\"sha512\":\"" + hash + "\"}}]}" );
	}

	private static byte[] jar( String id, String version, String depends )
	{
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream( bytes ))
		{
			zip.putNextEntry( new ZipEntry( "fabric.mod.json" ) );
			zip.write( ("{\"id\":\"" + id + "\",\"version\":\"" + version + "\",\"name\":\"" + id + "\",\"depends\":{" + depends + "}}")
					.getBytes( StandardCharsets.UTF_8 ) );
		}
		catch( IOException impossible )
		{
			throw new java.io.UncheckedIOException( impossible );
		}
		return bytes.toByteArray();
	}
}
