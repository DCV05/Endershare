package mods;

import java.nio.file.Path;
import java.util.List;

import app.ClientMods;
import app.MinecraftLauncher;
import minecraftServerManagement.ForgeUtils;
import minecraftServerManagement.LoaderKind;

/**
 * Las dos carpetas de mods de un mundo: la suya, que viaja con la copia, y la del
 * Minecraft con el que esta persona entra en el, que es solo de su ordenador.
 *
 * @param catalog null si no se sabe que version de Minecraft usa el mundo
 * @param own     null si no tiene un Minecraft con mods para esa version
 * @param copied  mods del mundo que la app copio en la carpeta de juego
 */
public record WorldMods( ModFolder world, ModFolder own, ModCatalog catalog, java.util.Set<String> copied )
{
	/** @param rememberedVersion la version que eligio para este mundo, o null */
	public static WorldMods of( Path world, String rememberedVersion )
	{
		return of( world, rememberedVersion, MinecraftLauncher.defaultMinecraftDirectory(), MinecraftLauncher.defaultProfilesFile() );
	}

	static WorldMods of( Path world, String rememberedVersion, Path minecraftDirectory, Path profiles )
	{
		ModFolder folder  = new ModFolder( world.resolve( "mods" ) );
		String version    = ForgeUtils.getMinecraftVersion( world );
		LoaderKind loader = LoaderKind.detect( world );
		if( version == null || version.isBlank() )
			return new WorldMods( folder, null, null, java.util.Set.of() );
		ModCatalog catalog = new ModCatalog( version, loader.displayName() );

		// La misma eleccion que hace «Jugar»: si no, se cambiarian los mods de un perfil
		// y se jugaria con otro
		List<String> candidates = MinecraftLauncher.installedVersionCandidates( minecraftDirectory, version );
		boolean chosen          = rememberedVersion != null && candidates.contains( rememberedVersion );
		var profile             = MinecraftLauncher.lastUsedProfile( profiles, chosen ? List.of( rememberedVersion ) : candidates );
		String playedWith       = chosen ? rememberedVersion : profile == null ? null : profile.versionId();
		if( playedWith == null || !MinecraftLauncher.isModdedVersion( playedWith, version ) )
			return new WorldMods( folder, null, catalog, java.util.Set.of() );

		Path game;
		if( loader != LoaderKind.FABRIC && ClientMods.worldHasMods( world ) )
			game = MinecraftLauncher.worldGameDirectory( minecraftDirectory, world.getFileName().toString() );
		else
			game = profile == null || profile.gameDirectory() == null ? minecraftDirectory : profile.gameDirectory();
		return new WorldMods( folder, new ModFolder( game.resolve( "mods" ) ), catalog, ClientMods.syncedNames( game ) );
	}

	/** Los que ha puesto esta persona, sin los que la app copio del mundo. */
	public List<ModFolder.Installed> ownMods()
	{
		return own == null ? List.of()
				: own.list().stream().filter( installed -> !copied.contains( installed.file().getFileName().toString() ) ).toList();
	}
}
