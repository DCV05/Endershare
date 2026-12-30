package jgit;

import static app.Texts.tr;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.CommitBuilder;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.RefUpdate;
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

	/** «World backup 1/2»: un mundo grande se sube por partes, y solo la última es un mundo entero. */
	private static final Pattern COPY   = Pattern.compile( "World backup (\\d+)/(\\d+) .*", Pattern.DOTALL );
	private static final String RETURN  = "World back to ";
	private static final int DAYS_BACK  = 14;

	public enum Origin
	{
		PLAYED,
		/** Una vuelta a otra copia, no una partida. */
		RETURN,
		/** Lo que alguien subió desde otro ordenador y quedó en su propia rama. */
		ASIDE
	}

	/** @param who el nombre con el que se subió */
	public record Copy( String commit, Instant at, String who, Origin origin )
	{
		public Copy( String commit, Instant at, String who )
		{
			this( commit, at, who, Origin.PLAYED );
		}

		private boolean isBack()
		{
			return origin == Origin.RETURN;
		}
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
				found.addAll( before.get( 0 ).isBack() ? before.subList( 0, Math.min( 2, before.size() ) ) : before.subList( 0, 1 ) );
				oldest = dayOf( found.get( found.size() - 1 ) );
			}
		}
		List<Copy> result = new ArrayList<>( thin( found, Instant.now() ) );
		result.addAll( keptAside( repoFullName, token ) );
		result.sort( java.util.Comparator.comparing( Copy::at ).reversed() );
		return List.copyOf( result );
	}

	private static final int ASIDE_SHOWN = 10;

	/** Lo que quedó aparte sale en la misma lista: es la única forma de llegar a ello sin saber de Git. */
	private static List<Copy> keptAside( String repoFullName, String token ) throws Exception
	{
		String repo      = GitUtils.githubApiBase() + "/repos/" + HostLock.encodedRepo( repoFullName );
		JsonNode refs    = get( repo + "/git/matching-refs/heads/" + GitUtils.OTHER_COPY_PREFIX, token );
		List<Copy> result = new ArrayList<>();
		for( int index = Math.max( 0, refs.size() - ASIDE_SHOWN ); index < refs.size(); index++ )
		{
			String commit   = refs.get( index ).path( "object" ).path( "sha" ).asText();
			JsonNode author = get( repo + "/git/commits/" + commit, token ).path( "author" );
			result.add( new Copy( commit, Instant.parse( author.path( "date" ).asText() ), author.path( "name" ).asText(), Origin.ASIDE ) );
		}
		return result;
	}

	private static JsonNode get( String url, String token ) throws Exception
	{
		HttpResponse<String> response = GitUtils.HTTP_CLIENT.send( GitUtils.authenticatedRequest( url, token ).GET().build(), HttpResponse.BodyHandlers.ofString() );
		if( response.statusCode() != 200 )
			throw new IOException( "Copies list failed: " + response.statusCode() );
		return GitUtils.JSON_MAPPER.readTree( response.body() );
	}

	private static LocalDate dayOf( Copy copy )
	{
		return copy.at().atZone( ZoneId.systemDefault() ).toLocalDate();
	}

	static List<Copy> thin( List<Copy> copies, Instant now )
	{
		Map<String, Copy> chosen = new LinkedHashMap<>();
		boolean leftBehind = false;
		for( Copy copy : copies )
		{
			// Al volver se promete que el mundo de ese momento se queda en la lista: es a
			// donde irá quien se arrepienta, caiga en la hora que caiga
			if( leftBehind )
				chosen.put( copy.commit(), copy );
			leftBehind = copy.isBack();
			if( chosen.containsKey( copy.commit() ) )
				continue;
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
		List<Copy> result = new ArrayList<>();
		for( JsonNode commit : get( url, token ) )
		{
			String message = commit.path( "commit" ).path( "message" ).asText( "" );
			JsonNode author = commit.path( "commit" ).path( "author" );
			Matcher copy = COPY.matcher( message );
			boolean back = message.startsWith( RETURN );
			if( back || copy.matches() && copy.group( 1 ).equals( copy.group( 2 ) ) )
				result.add( new Copy( commit.path( "sha" ).asText(), Instant.parse( author.path( "date" ).asText() ), author.path( "name" ).asText(),
						back ? Origin.RETURN : Origin.PLAYED ) );
		}
		return result;
	}

	// ---- FASE 3 — Volver -----------------------------------------------------

	/** Deja dicho en la carpeta, antes de tocarla, qué se estaba haciendo y cómo deshacerlo. */
	private static final String MARK = "endershare-going-back";
	static final String KEPT = "refs/endershare/before-undo-";
	/** Las que están en marcha ahora mismo en esta ventana, por carpeta de Git. */
	private static final Set<Path> GOING = ConcurrentHashMap.newKeySet();

	/** Con la hora de arranque: el sistema reutiliza los números de los procesos muertos. */
	static String runOf( ProcessHandle process )
	{
		return process.pid() + " " + process.info().startInstant().orElse( Instant.EPOCH );
	}

	/**
	 * Pone el mundo de una copia encima de la última y lo sube. Quien llama tiene
	 * el mundo parado, alineado con GitHub y a su nombre.
	 *
	 * <p>Primero se copia lo que haya en el disco: tras un apagón, la última hora
	 * jugada solo está ahí. Después, o se vuelve del todo o la carpeta queda como
	 * estaba, también si se va la luz a mitad ({@link #finishInterrupted}).</p>
	 */
	public static GitUtils.BackupPushResult goBackTo( Path server, Copy copy )
	{
		// Un mundo descargado con otro programa llega aqui sin proteger, y la copia de abajo
		// subiria el puerto y la memoria de este ordenador
		if( !GitUtils.protectMachineLocalFiles( server ) )
			return new GitUtils.BackupPushResult( false, 0, tr( "Local-only files could not be protected before the backup." ) );
		GitUtils.BackupPushResult saved = GitUtils.commitAndPush( server, false, true );
		if( !saved.success() )
			return new GitUtils.BackupPushResult( false, 0, tr( "First the world of now has to be copied, and it could not be. {0}", saved.message() ), saved.failure() );

		GitUtils.BackupPushResult result;
		try (Git git = Git.open( server.toFile() ))
		{
			Map<String, String> user = TokenStore.getSavedUserData();
			UsernamePasswordCredentialsProvider credentials = new UsernamePasswordCredentialsProvider( user.get( "nickname" ), user.get( "token" ) );
			Repository repo  = git.getRepository();
			ObjectId head    = repo.resolve( "HEAD" );
			RevCommit target = fetched( git, credentials, copy.commit() );
			Path gitFolder   = repo.getDirectory().toPath();
			Path mark        = gitFolder.resolve( MARK );
			result = null;
			GOING.add( gitFolder );
			try
			{
				// Entera o nada: una marca cortada por un apagon no diria a que hay que volver
				Path draft = gitFolder.resolve( MARK + ".new" );
				Files.writeString( draft, runOf( ProcessHandle.current() ) + "\n" + head.name() + "\n" + target.name() + "\n",
						StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE, StandardOpenOption.SYNC );
				Files.move( draft, mark, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING );
				putWorldBack( git, target );
				git.commit().setAuthor( user.get( "nickname" ), user.get( "email" ) ).setCommitter( user.get( "nickname" ), user.get( "email" ) )
						.setMessage( RETURN + "the copy of " + copy.at() + " (" + copy.commit().substring( 0, 7 ) + ")" ).call();
				result = GitUtils.pushConfirmed( git, credentials );
			}
			finally
			{
				try
				{
					// Si deshacer falla, la marca se queda: nadie copia ni arranca esta carpeta
					// hasta que se consiga
					if( result == null || !result.success() )
						undo( git, head, target );
					Files.deleteIfExists( mark );
				}
				catch( Exception stillHalfway )
				{
					app.Log.event( "GIT_BACKUP", "La vuelta a " + copy + " se queda a mitad", stillHalfway );
					result = new GitUtils.BackupPushResult( false, 0, halfway( stillHalfway ), app.Failure.of( stillHalfway ) );
				}
				finally
				{
					GOING.remove( gitFolder );
				}
			}
		}
		catch( Exception goingBackFailed )
		{
			app.Log.event( "GIT_BACKUP", "No se pudo volver a la copia " + copy, goingBackFailed );
			app.Failure failure = app.Failure.of( goingBackFailed );
			String told = isHalfway( server ) ? halfway( goingBackFailed ) : tr( "It could not go back: {0}. The world is as it was.", failure.what() );
			result = new GitUtils.BackupPushResult( false, 0, told, failure );
		}
		return result;
	}

	private static boolean isHalfway( Path server )
	{
		return Files.exists( server.resolve( ".git" ).resolve( MARK ) );
	}

	/** Otra ventana, u otro hilo de esta, tiene la carpeta a medio cambiar. */
	private static final class StillGoingBack extends IOException
	{
	}

	/** Lo que hay que leer cuando la carpeta sigue siendo la mezcla de dos mundos. */
	static String halfway( Exception why )
	{
		return why instanceof StillGoingBack ? tr( "This world is going back to another copy right now. Wait for it to finish." )
				: tr( "This world was left half way to another copy, and it could not be put right: {0}. Try again.", app.Failure.of( why ).what() );
	}

	/**
	 * Si una vuelta se quedó a mitad, la deshace. Lo llama todo lo que compara o
	 * copia una carpeta: lo que hay en el disco es la mezcla de dos mundos, y nadie
	 * puede tomarlo por el de ahora. Si no se puede deshacer, falla, y quien llama
	 * no sigue.
	 */
	static void finishInterrupted( Git git ) throws IOException, GitAPIException
	{
		Repository repo = git.getRepository();
		Path gitFolder  = repo.getDirectory().toPath();
		Path mark       = gitFolder.resolve( MARK );
		if( !Files.exists( mark ) )
			return;
		if( GOING.contains( gitFolder ) )
			throw new StillGoingBack();
		// Aunque llegue vacia o cortada dice lo principal, que el disco es una mezcla: lo que
		// falte se suple con la ultima copia hecha aqui
		List<String> lines = Files.readAllLines( mark );
		String owner       = lines.isEmpty() ? "" : lines.get( 0 );
		ObjectId head      = lines.size() > 1 && ObjectId.isId( lines.get( 1 ) ) ? ObjectId.fromString( lines.get( 1 ) ) : repo.resolve( "HEAD" );
		RevCommit target   = lines.size() > 2 && ObjectId.isId( lines.get( 2 ) ) ? commitOrNull( repo, ObjectId.fromString( lines.get( 2 ) ) ) : null;
		boolean isOurs     = owner.equals( runOf( ProcessHandle.current() ) );
		if( !isOurs && isAlive( owner ) )
			throw new StillGoingBack();
		// Quien puso ese cerrojo es el proceso que murió: no hay que esperar a que caduque
		if( !isOurs )
			Files.deleteIfExists( gitFolder.resolve( "index.lock" ) );
		if( isStillThere( repo, head ) )
		{
			keepWhatIsOnDisk( git );
			undo( git, head, target );
			app.Log.event( "GIT_BACKUP", "Una vuelta a otra copia se quedo a mitad en " + gitFolder + ": deshecha" );
		}
		else
			app.Log.event( "GIT_BACKUP", "Marca de una vuelta antigua en " + gitFolder + ": ya se ha copiado encima, no se deshace nada" );
		Files.deleteIfExists( mark );
	}

	private static boolean isAlive( String run )
	{
		return run.matches( "\\d{1,18} .+" ) && ProcessHandle.of( Long.parseLong( run.substring( 0, run.indexOf( ' ' ) ) ) )
				.filter( process -> process.isAlive() && runOf( process ).equals( run ) ).isPresent();
	}

	/** Si después de la vuelta cortada se hizo otra copia, deshacer sería borrarla. */
	private static boolean isStillThere( Repository repo, ObjectId head ) throws IOException
	{
		try (RevWalk walk = new RevWalk( repo ))
		{
			RevCommit now = walk.parseCommit( repo.resolve( "HEAD" ) );
			return now.equals( head ) || now.getFullMessage().startsWith( RETURN ) && now.getParentCount() == 1 && now.getParent( 0 ).equals( head );
		}
	}

	private static RevCommit commitOrNull( Repository repo, ObjectId id ) throws IOException
	{
		try (RevWalk walk = new RevWalk( repo ))
		{
			return walk.parseCommit( id );
		}
		catch( org.eclipse.jgit.errors.MissingObjectException gone )
		{
			return null;
		}
	}

	/**
	 * Entre la marca y hoy alguien ha podido jugar en esta carpeta con otro
	 * programa. Lo que haya queda en una referencia de este ordenador antes de
	 * deshacer.
	 */
	private static void keepWhatIsOnDisk( Git git ) throws IOException, GitAPIException
	{
		Repository repo = git.getRepository();
		git.add().addFilepattern( "." ).call();
		git.add().setUpdate( true ).addFilepattern( "." ).call();
		try (ObjectInserter objects = repo.newObjectInserter())
		{
			PersonIdent author   = new PersonIdent( "Endershare", "endershare@localhost" );
			CommitBuilder commit = new CommitBuilder();
			commit.setTreeId( repo.readDirCache().writeTree( objects ) );
			commit.setParentId( repo.resolve( "HEAD" ) );
			commit.setAuthor( author );
			commit.setCommitter( author );
			commit.setMessage( "Before undoing a return cut half way" );
			ObjectId kept = objects.insert( commit );
			objects.flush();
			RefUpdate ref = repo.updateRef( KEPT + System.currentTimeMillis() );
			ref.setNewObjectId( kept );
			RefUpdate.Result written = ref.update();
			if( written != RefUpdate.Result.NEW )
				throw new IOException( "Ref not written: " + written );
			app.Log.event( "GIT_BACKUP", "Lo que habia en el disco queda en " + ref.getName() );
		}
	}

	/**
	 * Todo como en {@code head}, y fuera lo que solo existía en la copia a la que se iba.
	 *
	 * @param target esa copia, o {@code null} si ya no está en este ordenador
	 */
	private static void undo( Git git, ObjectId head, RevCommit target ) throws IOException, GitAPIException
	{
		Repository repo = git.getRepository();
		git.reset().setMode( org.eclipse.jgit.api.ResetCommand.ResetType.HARD ).setRef( head.name() ).call();
		if( target == null )
			return;
		try (RevWalk walk = new RevWalk( repo ))
		{
			for( String path : differences( repo, walk.parseCommit( head ), target ).onlyInTarget() )
				Files.deleteIfExists( repo.getWorkTree().toPath().resolve( path ) );
		}
	}

	/** Un mundo descargado trae solo la última copia: la que se pide puede no estar aquí todavía. */
	private static RevCommit fetched( Git git, UsernamePasswordCredentialsProvider credentials, String commit ) throws Exception
	{
		Repository repo = git.getRepository();
		ObjectId id = ObjectId.fromString( commit );
		if( !repo.getObjectDatabase().has( id ) )
			git.fetch().setCredentialsProvider( credentials ).setTimeout( GitUtils.REMOTE_GIT_TIMEOUT_SECONDS ).setDepth( 1 )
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
		if( worldFolders( repo, target ).isEmpty() )
			throw new IOException( "That copy has no world" );
		Differences between;
		try (RevWalk walk = new RevWalk( repo ))
		{
			between = differences( repo, walk.parseCommit( repo.resolve( "HEAD" ) ), target );
		}
		List<String> wanted = new ArrayList<>( between.inBoth() );
		wanted.addAll( between.onlyInTarget() );
		if( wanted.isEmpty() && between.onlyNow().isEmpty() )
			throw new IOException( "That copy is the world of now" );
		if( !wanted.isEmpty() )
			git.checkout().setStartPoint( target.name() ).addPaths( wanted ).call();
		if( !between.onlyNow().isEmpty() )
		{
			var remove = git.rm();
			between.onlyNow().forEach( remove::addFilepattern );
			remove.call();
		}
	}

	/** Ficheros del mundo que cambian entre ahora y la copia; los iguales no salen. */
	private record Differences( List<String> inBoth, List<String> onlyNow, List<String> onlyInTarget )
	{
	}

	private static Differences differences( Repository repo, RevCommit now, RevCommit target ) throws IOException
	{
		Differences result = new Differences( new ArrayList<>(), new ArrayList<>(), new ArrayList<>() );
		Set<String> worlds = new LinkedHashSet<>( worldFolders( repo, target ) );
		worlds.addAll( worldFolders( repo, now ) );
		try (TreeWalk files = new TreeWalk( repo ))
		{
			files.addTree( now.getTree() );
			files.addTree( target.getTree() );
			files.setRecursive( true );
			files.setFilter( TreeFilter.ANY_DIFF );
			while( files.next() )
			{
				String path = files.getPathString();
				// Las copias de antes llevan dentro ficheros que ya no se copian, como el registro
				// de quien rompe cada bloque: el de este ordenador no esta en ningun otro sitio
				if( worlds.stream().noneMatch( world -> path.startsWith( world + "/" ) ) || GitBackupPreflight.isRuntimeOnly( Path.of( path ) ) )
					continue;
				if( files.getRawMode( 1 ) == 0 )
					result.onlyNow().add( path );
				else
					(files.getRawMode( 0 ) == 0 ? result.onlyInTarget() : result.inBoth()).add( path );
			}
		}
		return result;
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
