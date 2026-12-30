package app;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
	private static volatile Path owed = null;

	private WorldFileGuard()
	{
	}

	/** Justo antes de arrancar: estos son los ficheros que va a abrir el servidor. */
	public static void remember( Path server )
	{
		forget();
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
		owed = null;
	}

	/** El mundo ya está parado, pero sus ficheros cambiados no se han podido devolver todavía. */
	public static void leavePending( Path server )
	{
		owed = server;
	}

	public static boolean isPending( Path server )
	{
		return server.equals( owed );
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
