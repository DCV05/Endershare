package app;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * Vigila que nadie cambie por debajo los ficheros de un mundo encendido.
 *
 * <p>Minecraft abre cada región una vez y escribe siempre en ella. Si otro
 * programa la borra y pone otra con el mismo nombre, el servidor sigue
 * escribiendo en la borrada: todo parece ir bien y nada llega al disco. El
 * 30-dic-2026 pasó con 14 regiones durante hora y media.</p>
 *
 * <p>Se mira la identidad del fichero y no su fecha ni su contenido, que
 * cambian con cada guardado. Windows no la da y allí se compara la fecha de
 * creación, que se queda corta: puede no ver un cambio, pero no inventa ninguno.</p>
 */
public final class WorldFileGuard
{

	private static final Map<Path, Object> known = new ConcurrentHashMap<>();
	/** En disco: cerrar la aplicación no arregla los ficheros, y al reabrir se copiarían como buenos. */
	private static final String PENDING = ".git/endershare-changed-below";
	/** Y en memoria, por si el disco lleno que impidió devolverlos impide también apuntarlo. */
	private static volatile Path owed = null;

	private WorldFileGuard()
	{
	}

	/** Justo antes de arrancar: estos son los ficheros que va a abrir el servidor. */
	public static void remember( Path server )
	{
		forget();
		try
		{
			nothingPending( server );
		}
		catch( IOException stillThere )
		{
			Log.event( "WORLD_GUARD", "No se pudo quitar la lista de ficheros pendientes de " + server, stillThere );
		}
		for( Path file : regionFiles( server ) )
		{
			Object identity = identityOf( file );
			if( identity != null )
				known.put( file, identity );
		}
	}

	public static void forget()
	{
		known.clear();
	}

	/** El mundo ya está parado, pero estos ficheros cambiados no se han podido devolver todavía. */
	public static void leavePending( Path server, List<Path> files ) throws IOException
	{
		owed = server;
		Files.write( server.resolve( PENDING ), files.stream().map( file -> server.relativize( file ).toString() ).toList(), StandardOpenOption.CREATE,
				StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE, StandardOpenOption.SYNC );
	}

	public static boolean isPending( Path server )
	{
		return server.equals( owed ) || Files.exists( server.resolve( PENDING ) );
	}

	public static void nothingPending( Path server ) throws IOException
	{
		Files.deleteIfExists( server.resolve( PENDING ) );
		owed = null;
	}

	/** Los que hay que devolver: los que quedaron pendientes y los cambiados desde que se arrancó. */
	public static List<Path> toPutBack( Path server ) throws IOException
	{
		Set<Path> result = new LinkedHashSet<>();
		if( Files.exists( server.resolve( PENDING ) ) )
			Files.readAllLines( server.resolve( PENDING ) ).stream().filter( name -> !name.isBlank() ).map( server::resolve ).forEach( result::add );
		replaced().stream().filter( file -> file.startsWith( server ) ).forEach( result::add );
		return List.copyOf( result );
	}

	/** Los que ya no son el fichero con el que se arrancó, sea porque es otro o porque no está. */
	public static List<Path> replaced()
	{
		List<Path> result = new ArrayList<>();
		known.forEach( ( file, identity ) ->
		{
			if( !identity.equals( identityOf( file ) ) )
				result.add( file );
		} );
		return result;
	}

	private static List<Path> regionFiles( Path server )
	{
		List<Path> result = new ArrayList<>();
		try (Stream<Path> folders = Files.list( server ))
		{
			// Solo las carpetas que son un mundo: el .git de al lado tiene decenas de miles
			// de ficheros y recorrerlo retrasaba el arranque
			for( Path world : folders.filter( folder -> Files.exists( folder.resolve( "level.dat" ) ) ).toList() )
			{
				try (Stream<Path> files = Files.walk( world, 6 ))
				{
					files.filter( file -> file.toString().endsWith( ".mca" ) && hasContent( file ) ).forEach( result::add );
				}
			}
		}
		catch( IOException | java.io.UncheckedIOException unreadable )
		{
			Log.event( "WORLD_GUARD", "No se pudieron apuntar los ficheros de " + server, unreadable );
		}
		return result;
	}

	/** En exFAT y FAT32 un fichero vacío no tiene número hasta que se escribe en él, y parecería otro. */
	private static boolean hasContent( Path file )
	{
		return file.toFile().length() > 0;
	}

	private static Object identityOf( Path file )
	{
		Object result = null;
		try
		{
			BasicFileAttributes attributes = Files.readAttributes( file, BasicFileAttributes.class );
			result = attributes.fileKey() == null ? attributes.creationTime() : attributes.fileKey();
		}
		catch( IOException gone )
		{
			// Sin fichero no hay identidad: para quien compara, ya no es el mismo
		}
		return result;
	}
}
