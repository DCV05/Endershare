package mods;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;

/**
 * Lo que un mod dice de si mismo dentro de su jar.
 *
 * @param provides sus ids con su version, incluidos los de los mods que lleva dentro
 * @param depends  id -> rangos que valen (con uno basta). Solo Fabric: en Forge queda vacio
 * @param breaks   id -> rangos con los que no puede convivir
 */
public record ModJar( String id, String name, String version, Map<String, String> provides, Map<String, List<String>> depends,
		Map<String, List<String>> breaks )
{
	private static final JsonMapper JSON = JsonMapper.builder().enable( JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS ).build();
	private static final int NESTED_LEVELS = 3;

	/** Nunca falla: un jar que no se entiende sale con el nombre de su fichero. */
	public static ModJar read( Path jar )
	{
		String fileName = jar.getFileName().toString().replaceFirst( "\\.jar(\\.disabled)?$", "" );
		ModJar result   = null;
		try (InputStream content = Files.newInputStream( jar ))
		{
			result = read( content, NESTED_LEVELS );
		}
		catch( IOException | RuntimeException unreadable )
		{
			app.Log.event( "MODS", "No se pudo leer " + jar, unreadable );
		}
		return result != null ? result : new ModJar( fileName, fileName, "", Map.of(), Map.of(), Map.of() );
	}

	/** La imagen que lleva dentro, o null: no todos la ponen, y en Forge no se busca. */
	public static byte[] icon( Path jar )
	{
		try (ZipFile zip = new ZipFile( jar.toFile() ))
		{
			ZipEntry card = zip.getEntry( "fabric.mod.json" );
			if( card == null )
				return null;
			// O una ruta, o varias por tamaño: la ultima es la mas grande
			JsonNode icon = JSON.readTree( zip.getInputStream( card ).readAllBytes() ).path( "icon" );
			String path   = icon.asText( "" );
			for( JsonNode size : icon )
				path = size.asText();
			ZipEntry picture = path.isBlank() ? null : zip.getEntry( path );
			return picture == null ? null : zip.getInputStream( picture ).readAllBytes();
		}
		catch( IOException | RuntimeException unreadable )
		{
			return null;
		}
	}

	private static ModJar read( InputStream content, int levels ) throws IOException
	{
		JsonNode fabric            = null;
		String forge               = null;
		Map<String, String> nested = new HashMap<>();
		try (ZipInputStream zip = new ZipInputStream( content ))
		{
			for( ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry() )
			{
				String path = entry.getName();
				if( "fabric.mod.json".equals( path ) )
					fabric = JSON.readTree( zip.readAllBytes() );
				else if( "META-INF/mods.toml".equals( path ) || "META-INF/neoforge.mods.toml".equals( path ) )
					forge = new String( zip.readAllBytes(), StandardCharsets.UTF_8 );
				else if( levels > 0 && path.startsWith( "META-INF/jars/" ) && path.endsWith( ".jar" ) )
				{
					ModJar inside = read( new ByteArrayInputStream( zip.readAllBytes() ), levels - 1 );
					if( inside != null )
						nested.putAll( inside.provides() );
				}
			}
		}
		if( fabric != null )
			return fromFabric( fabric, nested );
		return forge == null ? null : fromForge( forge );
	}

	private static ModJar fromFabric( JsonNode data, Map<String, String> nested )
	{
		String id                    = data.path( "id" ).asText( "" );
		String version               = data.path( "version" ).asText( "" );
		Map<String, String> provides = new LinkedHashMap<>( nested );
		provides.put( id, version );
		data.path( "provides" ).forEach( other -> provides.put( other.asText(), version ) );
		return new ModJar( id, data.path( "name" ).asText( id ), version, provides, ranges( data.path( "depends" ) ), ranges( data.path( "breaks" ) ) );
	}

	private static Map<String, List<String>> ranges( JsonNode data )
	{
		Map<String, List<String>> result = new LinkedHashMap<>();
		data.fields().forEachRemaining( entry ->
		{
			List<String> options = new ArrayList<>();
			if( entry.getValue().isArray() )
				entry.getValue().forEach( option -> options.add( option.asText() ) );
			else
				options.add( entry.getValue().asText( "*" ) );
			result.put( entry.getKey(), options );
		} );
		return result;
	}

	private static ModJar fromForge( String toml )
	{
		String id      = value( toml, "modId" );
		String version = value( toml, "version" );
		// «${file.jarVersion}» lo rellena Forge al cargar: aqui no dice nada
		String shown   = version.startsWith( "$" ) ? "" : version;
		String name    = value( toml, "displayName" );
		return new ModJar( id, name.isBlank() ? id : name, shown, Map.of( id, shown ), Map.of(), Map.of() );
	}

	private static String value( String toml, String key )
	{
		Matcher found = Pattern.compile( "(?m)^\\s*" + key + "\\s*=\\s*[\"']([^\"']*)[\"']" ).matcher( toml );
		return found.find() ? found.group( 1 ) : "";
	}
}
