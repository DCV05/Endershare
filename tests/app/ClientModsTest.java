package app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClientModsTest
{
	@TempDir
	Path temporaryDirectory;

	@Test
	void copiesServerModsEnablesClientOnlyOnesAndLeavesPlayerModsAlone() throws Exception
	{
		Path world = temporaryDirectory.resolve( "CreateAll" );
		Path mods = Files.createDirectories( world.resolve( "mods" ) );
		Files.writeString( mods.resolve( "create-6.0.jar" ), "create" );
		Files.writeString( mods.resolve( "chat_heads-0.15.jar.disabled" ), "client only" );
		Files.writeString( mods.resolve( "README.txt" ), "no es un mod" );
		Path game = temporaryDirectory.resolve( "minecraft/endershare/CreateAll" );
		Files.createDirectories( game.resolve( "mods" ) );
		Files.writeString( game.resolve( "mods/shaders-del-jugador.jar" ), "mio" );

		assertTrue( ClientMods.worldHasMods( world ) );
		ClientMods.Sync first = ClientMods.sync( world, game );
		assertEquals( 2, first.copied() );
		assertEquals( 0, first.removed() );
		assertEquals( 3, first.total() );
		assertTrue( Files.exists( game.resolve( "mods/create-6.0.jar" ) ) );
		// El .disabled del server llega al cliente activado
		assertTrue( Files.exists( game.resolve( "mods/chat_heads-0.15.jar" ) ) );
		assertFalse( Files.exists( game.resolve( "mods/README.txt" ) ) );

		// Segundo JOIN sin cambios: no copia nada
		ClientMods.Sync again = ClientMods.sync( world, game );
		assertEquals( 0, again.copied() );

		// El host quita un mod: desaparece del cliente; lo del jugador se queda
		Files.delete( mods.resolve( "create-6.0.jar" ) );
		ClientMods.Sync pruned = ClientMods.sync( world, game );
		assertEquals( 1, pruned.removed() );
		assertFalse( Files.exists( game.resolve( "mods/create-6.0.jar" ) ) );
		assertTrue( Files.exists( game.resolve( "mods/shaders-del-jugador.jar" ) ) );
		assertEquals( 2, pruned.total() );
	}

	@Test
	void aWorldWithoutModsIsVanilla() throws Exception
	{
		Path world = Files.createDirectories( temporaryDirectory.resolve( "vanilla" ) );
		assertFalse( ClientMods.worldHasMods( world ) );
		Files.createDirectories( world.resolve( "mods" ) );
		assertFalse( ClientMods.worldHasMods( world ) );
		assertFalse( ClientMods.worldHasMods( null ) );
	}
}
