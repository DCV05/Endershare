package app;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Mundos de GitHub que esta persona no quiere ver en la lista de este ordenador
 * (pruebas viejas, sobre todo). Un repositorio por linea. Es solo de la vista:
 * el repositorio y sus copias ni se tocan.
 */
public final class HiddenWorlds
{
	private static final String STORAGE_FILE = "hidden_worlds.txt";

	private HiddenWorlds()
	{
	}

	public static synchronized Set<String> all()
	{
		Set<String> result = new LinkedHashSet<>();
		Path file          = AppPaths.dataFile( STORAGE_FILE );
		if( Files.isRegularFile( file ) )
		{
			try
			{
				for( String line : Files.readAllLines( file ) )
				{
					if( !line.isBlank() )
						result.add( line.trim() );
				}
			}
			catch( IOException unreadable )
			{
				// Sin la lista se ven todos: enseñar de mas nunca pierde un mundo
				Log.event( "HIDDEN_WORLDS", "No se pudo leer " + file, unreadable );
			}
		}
		return result;
	}

	public static synchronized void hide( String repoFullName )
	{
		Set<String> hidden = all();
		if( hidden.add( repoFullName ) )
			write( hidden );
	}

	public static synchronized void showAll()
	{
		write( Set.of() );
	}

	private static void write( Set<String> hidden )
	{
		Path file = AppPaths.dataFile( STORAGE_FILE );
		try
		{
			Files.createDirectories( file.getParent() );
			Files.write( file, hidden );
		}
		catch( IOException writeFailure )
		{
			Log.event( "HIDDEN_WORLDS", "No se pudo guardar " + file, writeFailure );
		}
	}
}
