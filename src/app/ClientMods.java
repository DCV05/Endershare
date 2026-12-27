package app;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Lleva los mods del server de un mundo a la carpeta de juego del cliente, para
 * que JOIN entre con el mismo pack que corre el host. Un server Forge/NeoForge
 * exige que el cliente lleve exactamente sus mods; sin esto el jugador se
 * quedaba en "mods incompatibles" con el launcher abierto.
 *
 * <p>Se copian los {@code .jar} de {@code mods/} y tambien los
 * {@code .jar.disabled}: un host desactiva en el server los mods que son solo
 * de cliente (minimapa, HUD...), y en el cliente esos son justo los que hacen
 * falta. Lo que la app dejo en otro JOIN y ya no esta en el mundo se retira; lo
 * que el jugador añadio por su cuenta no se toca (se lleva un manifiesto de lo
 * sincronizado).</p>
 */
public final class ClientMods
{

	static final String MANIFEST = ".endershare-synced-mods";

	/** Resumen de una sincronizacion; {@code total} es lo que hay en el cliente al terminar. */
	public record Sync( int copied, int removed, int total )
	{
	}

	private ClientMods()
	{
	}

	/** Los que la app copio del mundo a esta carpeta de juego: no son del jugador. */
	public static Set<String> syncedNames( Path gameDirectory )
	{
		Set<String> result = Set.of();
		Path manifest      = gameDirectory.resolve( "mods" ).resolve( MANIFEST );
		if( Files.isRegularFile( manifest ) )
		{
			try
			{
				result = new LinkedHashSet<>( Files.readAllLines( manifest ) );
			}
			catch( IOException unreadable )
			{
				// Sin la lista se ven todos como suyos, que es lo que habia
			}
		}
		return result;
	}

	/** Cierto si el mundo trae mods que sincronizar. */
	public static boolean worldHasMods( Path worldDirectory )
	{
		boolean result = false;
		Path mods = worldDirectory == null ? null : worldDirectory.resolve( "mods" );
		if( mods != null && Files.isDirectory( mods ) )
		{
			try (Stream<Path> entries = Files.list( mods ))
			{
				result = entries.anyMatch( ClientMods::isModJar );
			}
			catch( IOException unreadable )
			{
				// Sin acceso a mods/ se juega como vanilla
			}
		}
		return result;
	}

	/**
	 * Deja {@code gameDirectory/mods} con los mods del mundo. Solo copia lo que
	 * falta o cambio de tamaño, asi un segundo JOIN cuesta nada.
	 */
	public static Sync sync( Path worldDirectory, Path gameDirectory ) throws IOException
	{
		Path source = worldDirectory.resolve( "mods" );
		Path target = Files.createDirectories( gameDirectory.resolve( "mods" ) );
		Set<String> wanted = new LinkedHashSet<>();
		int copied = 0;
		try (Stream<Path> entries = Files.list( source ))
		{
			for( Path jar : entries.filter( ClientMods::isModJar ).sorted().toList() )
			{
				String name = clientName( jar );
				wanted.add( name );
				Path destination = target.resolve( name );
				if( !Files.isRegularFile( destination ) || Files.size( destination ) != Files.size( jar ) )
				{
					Files.copy( jar, destination, StandardCopyOption.REPLACE_EXISTING );
					copied++;
				}
			}
		}

		// Lo sincronizado en otra ocasion y ya ausente del mundo se retira; lo del
		// jugador (no esta en el manifiesto) se respeta
		int removed = 0;
		Path manifest = target.resolve( MANIFEST );
		if( Files.isRegularFile( manifest ) )
		{
			for( String previous : Files.readAllLines( manifest ) )
			{
				if( !previous.isBlank() && !wanted.contains( previous ) && Files.deleteIfExists( target.resolve( previous ) ) )
					removed++;
			}
		}
		Files.write( manifest, new ArrayList<>( wanted ) );

		int total;
		try (Stream<Path> entries = Files.list( target ))
		{
			total = (int) entries.filter( entry -> entry.getFileName().toString().endsWith( ".jar" ) ).count();
		}
		return new Sync( copied, removed, total );
	}

	/** Nombres que el cliente cargara: los .disabled del server vuelven a ser .jar. */
	static List<String> clientNames( List<Path> serverJars )
	{
		List<String> names = new ArrayList<>();
		for( Path jar : serverJars )
			names.add( clientName( jar ) );
		return names;
	}

	private static String clientName( Path jar )
	{
		String name = jar.getFileName().toString();
		return name.endsWith( ".jar.disabled" ) ? name.substring( 0, name.length() - ".disabled".length() ) : name;
	}

	private static boolean isModJar( Path entry )
	{
		String name = entry.getFileName().toString();
		return Files.isRegularFile( entry ) && (name.endsWith( ".jar" ) || name.endsWith( ".jar.disabled" ));
	}
}
