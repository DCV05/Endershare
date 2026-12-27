package mods;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static app.Texts.tr;

/** Una carpeta {@code mods}: la de un mundo o la del Minecraft de esta persona. */
public final class ModFolder
{
	private static final String DISABLED = ".disabled";

	/** Un mod puesto; apagado es el mismo fichero acabado en {@code .disabled}. */
	public record Installed( Path file, ModJar mod, boolean enabled )
	{
	}

	private final Path folder;

	public ModFolder( Path folder )
	{
		this.folder = folder;
	}

	public Path path()
	{
		return folder;
	}

	/** Por nombre. Una carpeta que aun no existe es una lista vacia. */
	public List<Installed> list()
	{
		List<Installed> result = new ArrayList<>();
		if( Files.isDirectory( folder ) )
		{
			try (Stream<Path> files = Files.list( folder ))
			{
				for( Path file : files.filter( ModFolder::isMod ).toList() )
					result.add( new Installed( file, ModJar.read( file ), !file.toString().endsWith( DISABLED ) ) );
			}
			catch( IOException unreadable )
			{
				app.Log.event( "MODS", "No se pudo leer " + folder, unreadable );
			}
		}
		result.sort( Comparator.comparing( installed -> installed.mod().name().toLowerCase() ) );
		return result;
	}

	private static boolean isMod( Path file )
	{
		String name = file.getFileName().toString();
		return Files.isRegularFile( file ) && (name.endsWith( ".jar" ) || name.endsWith( ".jar" + DISABLED ));
	}

	public void setEnabled( Installed installed, boolean enabled ) throws IOException
	{
		if( installed.enabled() == enabled )
			return;
		if( enabled )
			refuseIfAlone( installed );
		else
			refuseIfNeeded( installed );
		String name = installed.file().getFileName().toString();
		String next = enabled ? name.substring( 0, name.length() - DISABLED.length() ) : name + DISABLED;
		Files.move( installed.file(), installed.file().resolveSibling( next ) );
	}

	/** Sale de la carpeta pero no se borra: se guarda con los datos de la aplicacion. */
	public void remove( Installed installed ) throws IOException
	{
		refuseIfNeeded( installed );
		setAside( installed );
	}

	/** @return donde ha quedado guardado */
	private static Path setAside( Installed installed ) throws IOException
	{
		Path removed = Files.createDirectories( app.AppPaths.dataFile( "removed_mods" ) );
		return Files.move( installed.file(), removed.resolve( installed.file().getFileName() ), StandardCopyOption.REPLACE_EXISTING );
	}

	/**
	 * Mete unos ficheros y saca el que sustituyen, todo o nada: si uno no se puede
	 * mover (en Windows, porque el juego lo tiene abierto) queda como estaba.
	 *
	 * @param replaced null si no sustituyen a ninguno
	 */
	void swap( Collection<Path> incoming, Installed replaced ) throws IOException
	{
		Files.createDirectories( folder );
		List<Path> entered = new ArrayList<>();
		Path aside         = replaced == null ? null : setAside( replaced );
		try
		{
			for( Path file : incoming )
			{
				Path target = folder.resolve( file.getFileName() );
				// Sin pisar: un fichero con ese nombre es de otro, y no se podria devolver
				Files.move( file, target );
				entered.add( target );
			}
		}
		catch( IOException failure )
		{
			for( Path file : entered )
				Files.deleteIfExists( file );
			if( aside != null )
				Files.move( aside, replaced.file(), StandardCopyOption.REPLACE_EXISTING );
			throw failure;
		}
	}

	/** Encender un mod sin la libreria que pide, o junto a otro incompatible, deja el juego sin arrancar. */
	private void refuseIfAlone( Installed entering ) throws IOException
	{
		List<ModJar> before = new ArrayList<>( list().stream().filter( Installed::enabled ).map( Installed::mod ).toList() );
		List<ModJar> after  = new ArrayList<>( before );
		after.add( entering.mod() );
		List<String> problems = ModCatalog.problems( after );
		problems.removeAll( ModCatalog.problems( before ) );
		if( !problems.isEmpty() )
			throw new ModException( problems.getFirst() );
	}

	/** Quitar una libreria que otro usa deja el juego sin arrancar: se dice quien la necesita. */
	private void refuseIfNeeded( Installed leaving ) throws IOException
	{
		if( !leaving.enabled() )
			return;
		List<Installed> staying = list().stream().filter( other -> other.enabled() && !other.file().equals( leaving.file() ) ).toList();
		Map<String, String> left = provided( staying );
		for( Installed other : staying )
		{
			for( String needed : other.mod().depends().keySet() )
			{
				if( leaving.mod().provides().containsKey( needed ) && !left.containsKey( needed ) )
					throw new ModException( tr( "{0} needs it. Turn that one off first.", other.mod().name() ) );
			}
		}
	}

	static Map<String, String> provided( List<Installed> mods )
	{
		Map<String, String> result = new HashMap<>();
		mods.stream().filter( Installed::enabled ).forEach( installed -> result.putAll( installed.mod().provides() ) );
		return result;
	}
}
