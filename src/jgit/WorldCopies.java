package jgit;

import static app.Texts.tr;

import java.io.IOException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.treewalk.filter.TreeFilter;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Las copias que GitHub ya guarda de un mundo, y volver a una de ellas.
 *
 * <p>Volver no borra nada: el mundo de antes se pone como una copia MÁS, encima
 * de la última, así que lo de ahora sigue en la lista y se puede deshacer. Solo
 * cambian las carpetas del mundo; los mods y los ajustes se quedan como están.</p>
 */
public final class WorldCopies
{

	// ---- FASE 1 — Contratos --------------------------------------------------

	/** Así empiezan los commits que son un mundo entero, y no el fichero de hosting ni una unión. */
	private static final List<String> COPY_MESSAGES = List.of( "World backup ", "World back to " );
	private static final int DAYS_BACK = 14;

	/** @param who el nombre con el que se subió */
	public record Copy( String commit, Instant at, String who )
	{
	}

	private WorldCopies()
	{
	}

	// ---- FASE 2 — La lista ---------------------------------------------------

	/**
	 * Las copias entre las que tiene sentido elegir, de la más nueva a la más
	 * vieja: todas las de la última hora, una por hora del último día y una por
	 * día de las dos semanas anteriores. Con una copia cada diez minutos, la lista
	 * entera son mil renglones iguales.
	 */
	public static List<Copy> of( String repoFullName ) throws Exception
	{
		String token = TokenStore.getSavedUserData().get( "token" );
		List<Copy> found = new ArrayList<>( ask( repoFullName, token, "per_page=100" ) );
		if( found.size() > 0 )
		{
			LocalDate oldest = dayOf( found.get( found.size() - 1 ) );
			for( int back = 0; back < DAYS_BACK; back++ )
			{
				// La última de cada día que no ha cabido en la primera página. Sin ninguna en
				// ese día, GitHub da la de antes y se salta directamente hasta ella
				Instant dayEnds = oldest.atStartOfDay( ZoneId.systemDefault() ).toInstant();
				List<Copy> before = ask( repoFullName, token, "per_page=10&until=" + dayEnds );
				if( before.isEmpty() )
					break;
				found.add( before.get( 0 ) );
				oldest = dayOf( before.get( 0 ) );
			}
		}
		return thin( found, Instant.now() );
	}

	private static LocalDate dayOf( Copy copy )
	{
		return copy.at().atZone( ZoneId.systemDefault() ).toLocalDate();
	}

	static List<Copy> thin( List<Copy> copies, Instant now )
	{
		Map<String, Copy> chosen = new LinkedHashMap<>();
		for( Copy copy : copies )
		{
			Duration age = Duration.between( copy.at(), now );
			String moment = copy.at().atZone( ZoneId.systemDefault() ).toString();
			String slot = age.toMinutes() < 60 ? copy.commit() : age.toHours() < 24 ? moment.substring( 0, 13 ) : moment.substring( 0, 10 );
			chosen.putIfAbsent( slot, copy );
		}
		return List.copyOf( chosen.values() );
	}

	private static List<Copy> ask( String repoFullName, String token, String query ) throws Exception
	{
		String url = GitUtils.githubApiBase() + "/repos/" + HostLock.encodedRepo( repoFullName ) + "/commits?" + query;
		HttpRequest request = GitUtils.authenticatedRequest( url, token ).GET().build();
		HttpResponse<String> response = GitUtils.HTTP_CLIENT.send( request, HttpResponse.BodyHandlers.ofString() );
		if( response.statusCode() != 200 )
			throw new IOException( "Copies list failed: " + response.statusCode() );

		List<Copy> result = new ArrayList<>();
		for( JsonNode commit : GitUtils.JSON_MAPPER.readTree( response.body() ) )
		{
			String message = commit.path( "commit" ).path( "message" ).asText( "" );
			JsonNode author = commit.path( "commit" ).path( "author" );
			if( COPY_MESSAGES.stream().anyMatch( message::startsWith ) && !message.startsWith( "World backup: " ) )
				result.add( new Copy( commit.path( "sha" ).asText(), Instant.parse( author.path( "date" ).asText() ), author.path( "name" ).asText() ) );
		}
		return result;
	}

	// ---- FASE 3 — Volver -----------------------------------------------------

	/**
	 * Pone el mundo de una copia encima de la última y lo sube. Quien llama tiene
	 * el mundo parado, alineado con GitHub y a su nombre.
	 *
	 * <p>Si algo falla a mitad, la carpeta vuelve a la última copia confirmada: o
	 * se vuelve del todo o no se ha tocado nada.</p>
	 */
	public static GitUtils.BackupPushResult goBackTo( Path server, Copy copy )
	{
		GitUtils.BackupPushResult result;
		try (Git git = Git.open( server.toFile() ))
		{
			Map<String, String> user = TokenStore.getSavedUserData();
			UsernamePasswordCredentialsProvider credentials = new UsernamePasswordCredentialsProvider( user.get( "nickname" ), user.get( "token" ) );
			ObjectId head = git.getRepository().resolve( "HEAD" );
			result = null;
			try
			{
				RevCommit target = fetched( git, credentials, copy.commit() );
				putWorldBack( git, target );
				git.commit().setAuthor( user.get( "nickname" ), user.get( "email" ) ).setCommitter( user.get( "nickname" ), user.get( "email" ) )
						.setMessage( "World back to the copy of " + copy.at() + " (" + copy.commit().substring( 0, 7 ) + ")" ).call();
				result = GitUtils.pushConfirmed( git, credentials );
			}
			finally
			{
				if( result == null || !result.success() )
					git.reset().setMode( org.eclipse.jgit.api.ResetCommand.ResetType.HARD ).setRef( head.name() ).call();
			}
		}
		catch( Exception goingBackFailed )
		{
			app.Log.event( "GIT_BACKUP", "No se pudo volver a la copia " + copy, goingBackFailed );
			app.Failure failure = app.Failure.of( goingBackFailed );
			result = new GitUtils.BackupPushResult( false, 0, tr( "It could not go back: {0}. The world is as it was.", failure.what() ), failure );
		}
		return result;
	}

	/** Un mundo descargado trae solo la última copia: la que se pide puede no estar aquí todavía. */
	private static RevCommit fetched( Git git, UsernamePasswordCredentialsProvider credentials, String commit ) throws Exception
	{
		Repository repo = git.getRepository();
		ObjectId id = ObjectId.fromString( commit );
		if( !repo.getObjectDatabase().has( id ) )
			git.fetch().setCredentialsProvider( credentials ).setDepth( 1 )
					.setRefSpecs( new RefSpec( commit + ":refs/endershare/wanted" ) )
					.setProgressMonitor( app.TransferProgress.monitorFor( tr( "Downloading that copy" ) ) ).call();
		try (RevWalk walk = new RevWalk( repo ))
		{
			return walk.parseCommit( id );
		}
		finally
		{
			app.TransferProgress.done();
		}
	}

	private static void putWorldBack( Git git, RevCommit target ) throws Exception
	{
		Repository repo = git.getRepository();
		List<String> changed = new ArrayList<>();
		List<String> gone    = new ArrayList<>();
		try (RevWalk walk = new RevWalk( repo ); TreeWalk files = new TreeWalk( repo ))
		{
			RevCommit now = walk.parseCommit( repo.resolve( "HEAD" ) );
			Set<String> worlds = new LinkedHashSet<>( worldFolders( repo, target ) );
			worlds.addAll( worldFolders( repo, now ) );
			if( worldFolders( repo, target ).isEmpty() )
				throw new IOException( "That copy has no world" );
			files.addTree( now.getTree() );
			files.addTree( target.getTree() );
			files.setRecursive( true );
			files.setFilter( TreeFilter.ANY_DIFF );
			while( files.next() )
			{
				String path = files.getPathString();
				if( worlds.stream().anyMatch( world -> path.startsWith( world + "/" ) ) )
					(files.getRawMode( 1 ) == 0 ? gone : changed).add( path );
			}
		}
		if( changed.isEmpty() && gone.isEmpty() )
			throw new IOException( "That copy is the world of now" );
		if( !changed.isEmpty() )
			git.checkout().setStartPoint( target.name() ).addPaths( changed ).call();
		if( !gone.isEmpty() )
		{
			var remove = git.rm();
			gone.forEach( remove::addFilepattern );
			remove.call();
		}
	}

	/** Una carpeta es un mundo si tiene level.dat: el principal y, en algunos servidores, uno por dimensión. */
	private static Set<String> worldFolders( Repository repo, RevCommit commit ) throws IOException
	{
		Set<String> result = new LinkedHashSet<>();
		try (TreeWalk files = new TreeWalk( repo ))
		{
			files.addTree( commit.getTree() );
			files.setRecursive( false );
			while( files.next() )
			{
				if( files.isSubtree() && files.getDepth() == 0 )
					files.enterSubtree();
				else if( files.getPathString().endsWith( "/level.dat" ) )
					result.add( files.getPathString().substring( 0, files.getPathString().length() - "/level.dat".length() ) );
			}
		}
		return result;
	}
}
