package app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MinecraftLauncherTest
{
	@TempDir
	Path temporaryDirectory;

	private static final ObjectMapper JSON = new ObjectMapper();

	@Test
	void createsTheProfileWithTheWorldVersionAndKeepsExistingOnes() throws Exception
	{
		Path profiles = temporaryDirectory.resolve( "launcher_profiles.json" );
		Files.writeString( profiles, """
				{ "profiles": { "vanilla": { "name": "Latest", "lastVersionId": "latest-release" } }, "settings": {} }
				""" );

		assertTrue( MinecraftLauncher.upsertProfile( profiles, "farmland", "1.19" ) );

		JsonNode root = JSON.readTree( Files.readString( profiles ) );
		JsonNode created = root.path( "profiles" ).path( MinecraftLauncher.PROFILE_ID );
		assertEquals( "Endershare · farmland", created.path( "name" ).asText() );
		assertEquals( "1.19", created.path( "lastVersionId" ).asText() );
		// Los perfiles del usuario no se tocan
		assertEquals( "latest-release", root.path( "profiles" ).path( "vanilla" ).path( "lastVersionId" ).asText() );
	}

	@Test
	void reusesTheSameProfileInsteadOfAccumulatingOnePerPlay() throws Exception
	{
		Path profiles = temporaryDirectory.resolve( "launcher_profiles.json" );
		Files.writeString( profiles, "{ \"profiles\": {} }" );

		assertTrue( MinecraftLauncher.upsertProfile( profiles, "farmland", "1.19" ) );
		assertTrue( MinecraftLauncher.upsertProfile( profiles, "otro_mundo", "1.20.1" ) );

		JsonNode root = JSON.readTree( Files.readString( profiles ) );
		assertEquals( 1, root.path( "profiles" ).size() );
		assertEquals( "1.20.1",
				root.path( "profiles" ).path( MinecraftLauncher.PROFILE_ID ).path( "lastVersionId" ).asText() );
	}

	@Test
	void refusesWhenTheLauncherIsNotInstalledOrTheVersionIsUnknown() throws Exception
	{
		Path missing = temporaryDirectory.resolve( "no-launcher/launcher_profiles.json" );
		assertFalse( MinecraftLauncher.upsertProfile( missing, "farmland", "1.19" ) );

		Path profiles = temporaryDirectory.resolve( "launcher_profiles.json" );
		Files.writeString( profiles, "{ \"profiles\": {} }" );
		// Sin version conocida no se escribe un perfil que apunte a la nada
		assertFalse( MinecraftLauncher.upsertProfile( profiles, "farmland", null ) );
		assertEquals( 0, JSON.readTree( Files.readString( profiles ) ).path( "profiles" ).size() );
	}

	@Test
	void offersVanillaFirstAndTheInstalledVariantsOfTheSameVersion() throws Exception
	{
		Path minecraft = temporaryDirectory.resolve( "minecraft" );
		Files.createDirectories( minecraft.resolve( "versions/1.21.7" ) );
		Files.createDirectories( minecraft.resolve( "versions/fabric-loader-0.16.9-1.21.7" ) );
		Files.createDirectories( minecraft.resolve( "versions/1.20.1" ) );
		Files.createDirectories( minecraft.resolve( "versions/" + MinecraftLauncher.QUICK_PLAY_VERSION_ID ) );

		var candidates = MinecraftLauncher.installedVersionCandidates( minecraft, "1.21.7" );

		// La vanilla exacta va primero (el launcher la descarga si falta); la de
		// otra version y nuestra version quick-play no aparecen jamas
		assertEquals( java.util.List.of( "1.21.7", "fabric-loader-0.16.9-1.21.7" ), candidates );

		// Sin carpeta versions/, la vanilla sola sigue siendo una oferta valida
		assertEquals( java.util.List.of( "1.19" ),
				MinecraftLauncher.installedVersionCandidates( temporaryDirectory.resolve( "missing" ), "1.19" ) );
	}

	@Test
	void writesTheQuickPlayVersionInheritingTheChosenBase() throws Exception
	{
		Path minecraft = temporaryDirectory.resolve( "minecraft" );

		assertTrue( MinecraftLauncher.writeQuickPlayVersion( minecraft, "1.21.7", "farm.ply.gg:123" ) );

		Path json = minecraft.resolve( "versions/" + MinecraftLauncher.QUICK_PLAY_VERSION_ID
				+ "/" + MinecraftLauncher.QUICK_PLAY_VERSION_ID + ".json" );
		JsonNode version = JSON.readTree( Files.readString( json ) );
		assertEquals( MinecraftLauncher.QUICK_PLAY_VERSION_ID, version.path( "id" ).asText() );
		assertEquals( "1.21.7", version.path( "inheritsFrom" ).asText() );
		assertEquals( "--quickPlayMultiplayer", version.path( "arguments" ).path( "game" ).get( 0 ).asText() );
		assertEquals( "farm.ply.gg:123", version.path( "arguments" ).path( "game" ).get( 1 ).asText() );

		// Cada JOIN reescribe la direccion: el host pudo cambiar de tunel o IP
		assertTrue( MinecraftLauncher.writeQuickPlayVersion( minecraft, "1.21.7", "9.9.9.9:25565" ) );
		JsonNode rewritten = JSON.readTree( Files.readString( json ) );
		assertEquals( "9.9.9.9:25565", rewritten.path( "arguments" ).path( "game" ).get( 1 ).asText() );
	}

	@Test
	void remembersTheChosenJoinVersionPerWorld() throws Exception
	{
		System.setProperty( "endershare.dataDirectory", temporaryDirectory.resolve( "data" ).toString() );
		try
		{
			assertEquals( null, MinecraftLauncher.rememberedJoinVersion( "DCV05/farmland_mc" ) );
			MinecraftLauncher.rememberJoinVersion( "DCV05/farmland_mc", "fabric-loader-0.16.9-1.21.7" );
			assertEquals( "fabric-loader-0.16.9-1.21.7", MinecraftLauncher.rememberedJoinVersion( "DCV05/farmland_mc" ) );
			assertEquals( null, MinecraftLauncher.rememberedJoinVersion( "DCV05/otro_mundo" ) );
		}
		finally
		{
			System.clearProperty( "endershare.dataDirectory" );
		}
	}

	@Test
	void offersNeoForgeByItsInheritedVersionEvenThoughTheIdDoesNotContainIt() throws Exception
	{
		Path minecraft = temporaryDirectory.resolve( "minecraft" );
		Path neoforge = Files.createDirectories( minecraft.resolve( "versions/neoforge-21.1.250" ) );
		Files.writeString( neoforge.resolve( "neoforge-21.1.250.json" ),
				"{\"id\":\"neoforge-21.1.250\",\"inheritsFrom\":\"1.21.1\",\"type\":\"release\"}" );
		Path other = Files.createDirectories( minecraft.resolve( "versions/neoforge-20.4.100" ) );
		Files.writeString( other.resolve( "neoforge-20.4.100.json" ), "{\"id\":\"neoforge-20.4.100\",\"inheritsFrom\":\"1.20.4\"}" );
		Files.createDirectories( minecraft.resolve( "versions/broken" ) );
		Files.writeString( minecraft.resolve( "versions/broken/broken.json" ), "{not json" );

		assertEquals( java.util.List.of( "1.21.1", "neoforge-21.1.250" ),
				MinecraftLauncher.installedVersionCandidates( minecraft, "1.21.1" ) );
		assertTrue( MinecraftLauncher.isModdedVersion( "neoforge-21.1.250", "1.21.1" ) );
		assertFalse( MinecraftLauncher.isModdedVersion( "1.21.1", "1.21.1" ) );
	}

	@Test
	void profileCanPointAtAWorldGameDirectoryWithAHeapForMods() throws Exception
	{
		Path profiles = temporaryDirectory.resolve( "launcher_profiles.json" );
		Files.writeString( profiles, "{\"profiles\":{}}" );
		Path gameDirectory = MinecraftLauncher.worldGameDirectory( temporaryDirectory, "Create All" );
		assertTrue( gameDirectory.endsWith( Path.of( "endershare", "Create_All" ) ) );

		assertTrue( MinecraftLauncher.upsertProfile( profiles, "CreateAll", "neoforge-21.1.250", gameDirectory ) );
		JsonNode profile = JSON.readTree( Files.readString( profiles ) ).path( "profiles" ).path( MinecraftLauncher.PROFILE_ID );
		assertEquals( gameDirectory.toString(), profile.path( "gameDir" ).asText() );
		assertTrue( profile.path( "javaArgs" ).asText().contains( "-Xmx" ) );

		// Un heap fijado por el jugador se respeta; sin carpeta propia, gameDir se quita
		assertTrue( MinecraftLauncher.upsertProfile( profiles, "CreateAll", "neoforge-21.1.250", gameDirectory ) );
		assertEquals( MinecraftLauncher.MODDED_HEAP,
				JSON.readTree( Files.readString( profiles ) ).path( "profiles" ).path( MinecraftLauncher.PROFILE_ID ).path( "javaArgs" ).asText() );
		assertTrue( MinecraftLauncher.upsertProfile( profiles, "farmland", "1.19", null ) );
		assertFalse( JSON.readTree( Files.readString( profiles ) ).path( "profiles" ).path( MinecraftLauncher.PROFILE_ID ).has( "gameDir" ) );
	}

	@Test
	void aVersionIsNotAnotherOneThatStartsTheSame()
	{
		assertTrue( MinecraftLauncher.namesVersion( "fabric-loader-0.20.1-1.19", "1.19" ) );
		assertTrue( MinecraftLauncher.namesVersion( "1.19-forge-41.1.0", "1.19" ) );
		assertFalse( MinecraftLauncher.namesVersion( "fabric-loader-0.16.10-1.19.2", "1.19" ) );
		assertFalse( MinecraftLauncher.namesVersion( "fabric-loader-0.1.19-1.21", "1.19" ) );
	}

	@Test
	void theGameEntersByItselfOnlySinceTheVersionThatCan()
	{
		assertFalse( MinecraftLauncher.supportsQuickPlay( "1.19" ) );
		assertFalse( MinecraftLauncher.supportsQuickPlay( "1.19.4" ) );
		assertTrue( MinecraftLauncher.supportsQuickPlay( "1.20" ) );
		assertTrue( MinecraftLauncher.supportsQuickPlay( "26.4.1" ) );
		assertFalse( MinecraftLauncher.supportsQuickPlay( null ) );
	}

	@Test
	void playsWithTheirOwnLastProfileThatFitsTheWorld() throws Exception
	{
		Path profiles = temporaryDirectory.resolve( "launcher_profiles.json" );
		Files.writeString( profiles, """
				{ "profiles": {
					"viejo":    { "lastVersionId": "1.19", "lastUsed": "2026-12-01T10:00:00.000Z" },
					"shaders":  { "lastVersionId": "fabric-loader-0.20.1-1.19", "lastUsed": "2026-12-26T10:00:00.000Z",
					              "gameDir": "/juego/shaders", "javaArgs": "-Xmx8G" },
					"otro":     { "lastVersionId": "26.4.1", "lastUsed": "2026-12-27T10:00:00.000Z" },
					"p2pmss-world": { "lastVersionId": "1.19", "lastUsed": "2026-12-27T11:00:00.000Z" } } }
				""" );
		var profile = MinecraftLauncher.lastUsedProfile( profiles, java.util.List.of( "1.19", "fabric-loader-0.20.1-1.19" ) );
		assertEquals( "fabric-loader-0.20.1-1.19", profile.versionId() );
		assertEquals( Path.of( "/juego/shaders" ), profile.gameDirectory() );

		assertTrue( MinecraftLauncher.upsertProfile( profiles, "farmland", profile.versionId(), profile.gameDirectory(), profile.javaArgs() ) );
		String written = Files.readString( profiles );
		assertTrue( written.contains( "/juego/shaders" ) && written.contains( "Endershare · farmland" ) );
		assertEquals( null, MinecraftLauncher.lastUsedProfile( profiles, java.util.List.of( "1.21" ) ) );
	}
}
