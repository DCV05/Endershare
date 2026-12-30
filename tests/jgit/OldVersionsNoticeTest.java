package jgit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import e2e.MockGitHub;

/** El aviso para versiones viejas se renueva mientras el mundo sea nuestro, y solo entonces. */
class OldVersionsNoticeTest
{
	private static final String WORLD = "dcv/farmland";

	@TempDir
	Path temporaryDirectory;

	private MockGitHub github;

	@BeforeEach
	void openSession() throws Exception
	{
		System.setProperty( "endershare.dataDirectory",
				Files.createDirectories( temporaryDirectory.resolve( "data" ) ).toString() );
		github = MockGitHub.start();
		System.setProperty( "endershare.githubApiBase", github.baseUrl() );
		github.registerRepository( WORLD );
		HostLock.setPingerForTests( address -> app.ServerPing.Result.unreachable() );
		HostLock.publishDetails( new HostLock.HostDetails( "farm.craft.ply.gg", -1, -1, "1.19" ) );
	}

	@AfterEach
	void closeSession()
	{
		HostLock.release( WORLD );
		TokenStore.invalidateSession();
		System.clearProperty( "endershare.dataDirectory" );
		System.clearProperty( "endershare.githubApiBase" );
		HostLock.clearPublishedDetails();
		HostLock.setPingerForTests( null );
		github.close();
	}

	private void actAs( String nickname )
	{
		assertTrue( TokenStore.saveUserData( nickname, nickname + "@example.test", "token" ) );
	}

	@Test
	void theHostRenewsItAndWhoeverWasRelievedDoesNot() throws Exception
	{
		actAs( "daniel" );
		assertTrue( HostLock.acquire( WORLD ).acquired() );
		String first = github.seenByOldVersions( WORLD ).path( "started_at" ).asText();
		Thread.sleep( 5 );
		HostLock.renewOldNotice( WORLD );
		assertNotEquals( first, github.seenByOldVersions( WORLD ).path( "started_at" ).asText() );

		actAs( "victor" );
		assertTrue( HostLock.acquire( WORLD, true ).acquired() );
		actAs( "daniel" );
		HostLock.renewOldNotice( WORLD );
		assertEquals( "victor", github.seenByOldVersions( WORLD ).path( "host_nickname" ).asText() );
	}
}
