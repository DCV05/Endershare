package jgit;

import static app.Texts.tr;

import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import view.components.Dialogs;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.PullResult;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.dircache.DirCacheEditor;
import org.eclipse.jgit.dircache.DirCacheEntry;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.PushResult;
import org.eclipse.jgit.transport.RemoteRefUpdate;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import minecraftServerManagement.ForgeUtils;
import view.MainFrame;

/**
 * Todo el trato con Git y con la API de GitHub: alta del repositorio privado del
 * mundo, backups por lotes verificados, invitaciones a otros peers y autosave en
 * caliente mientras el servidor corre.
 *
 * <p>Dos decisiones gobiernan este fichero. La primera: un backup solo se da por
 * bueno cuando GitHub confirma el push, nunca cuando el commit local existe; por
 * eso cada lote se comprueba antes de crear el siguiente. La segunda: todas las
 * operaciones remotas llevan timeout, porque una red colgada a medias dejaba
 * push y pull bloqueados para siempre y con ellos el botón STOP.</p>
 *
 * <p>Los métodos son síncronos por diseño: quien los llame debe hacerlo fuera
 * del hilo de eventos de Swing.</p>
 */
public final class GitUtils
{

	// ---- FASE 1 — Estado compartido y contratos de resultado ---------------

	public static volatile boolean serverAutoSaveIsActive = false;
	public static int autoSaveSecondsInterval = 10/*minutes*/ * 60; // Default 10 min: pierde poco y no infla el repo.
	public static Thread autoSaveProcess = null; //By default.

	public static final Path JOINED_REPOS = app.AppPaths.dataFile( "joined_repos.properties" );
	private static final String GITHUB_API_PROPERTY = "endershare.githubApiBase";
	static final Duration REQUEST_TIMEOUT = Duration.ofSeconds( 30 );
	// Sin timeout, una red colgada a medias deja push/pull bloqueados para siempre
	// (y con ellos el boton STOP). Valores generosos para mundos grandes.
	static final int REMOTE_GIT_TIMEOUT_SECONDS = 600;
	static final int CLONE_TIMEOUT_SECONDS = 1800;
	static final HttpClient HTTP_CLIENT = HttpClient.newBuilder().connectTimeout( REQUEST_TIMEOUT ).build();
	static final ObjectMapper JSON_MAPPER = new ObjectMapper();
	private static final String BACKUP_IGNORE_START = "# BEGIN Endershare MANAGED BACKUP EXCLUDES";
	private static final String BACKUP_IGNORE_END = "# END Endershare MANAGED BACKUP EXCLUDES";
	/**
	 * Reconoce el bloque gestionado escrito por CUALQUIER version de la aplicacion,
	 * no solo por la actual. Con el marcador literal, al renombrar P2PMSS a
	 * Endershare el bloque viejo dejo de casar, se conservo como si fuera una regla
	 * del usuario y cada peer acabo con un .gitignore distinto: ese fue el conflicto
	 * que bloqueo un servidor entero.
	 */
	private static final Pattern MANAGED_BLOCK_START = Pattern.compile( "^#\\s*BEGIN\\s+\\S+\\s+MANAGED BACKUP EXCLUDES\\s*$" );
	private static final Pattern MANAGED_BLOCK_END = Pattern.compile( "^#\\s*END\\s+\\S+\\s+MANAGED BACKUP EXCLUDES\\s*$" );
	private static final List<String> BACKUP_IGNORE_LINES = List.of(
			BACKUP_IGNORE_START,
			"# Runtime output and local rollback data are not part of a playable server backup.",
			"/logs/",
			"/crash-reports/",
			"/world-import-backups/",
			"/.endershare-import-*/",
			"/bluemap/",
			"/.fabric/",
			"# El registro de bloques es de esta maquina y cambia cada segundo: si",
			"# viajara, cada respaldo arrastraria una base entera que ademas crece.",
			"**/ledger.sqlite",
			"**/ledger.sqlite-*",
			"# La RAM del server es por-maquina: compartirla solo genera conflictos.",
			"/user_jvm_args.txt",
			"# La configuracion del mapa la reescribe la aplicacion en cada arranque",
			"# (ServerSideMap): si viaja, dos peers con ajustes distintos chocan en",
			"# cada sincronizacion y ademas se pisan el valor puesto a mano.",
			"/config/bluemap/",
			"# Copia de seguridad que hace Minecraft de level.dat y playerdata: es",
			"# redundante al 100 % y aparecia en 80 de cada 116 respaldos.",
			"**/*.dat_old",
			"**/session.lock",
			"**/*.tmp",
			"**/.DS_Store",
			BACKUP_IGNORE_END );

	public record GitHubRepositoryResult( boolean success, String cloneUrl, int statusCode, String message, boolean existing )
	{
		/** Repositorio recien creado en la cuenta del usuario. */
		static GitHubRepositoryResult created( String cloneUrl, int statusCode )
		{
			return new GitHubRepositoryResult( true, cloneUrl, statusCode, tr( "Repository created." ), false );
		}

		/** El repositorio ya estaba en GitHub y se reutiliza tal cual. */
		static GitHubRepositoryResult existingLinked( String cloneUrl, int statusCode )
		{
			return new GitHubRepositoryResult( true, cloneUrl, statusCode, tr( "The existing repository will be linked." ), true );
		}

		/** Fallo antes de hablar con GitHub: no hay codigo de estado que dar. */
		static GitHubRepositoryResult failure( String message )
		{
			return new GitHubRepositoryResult( false, null, 0, message, false );
		}

		static GitHubRepositoryResult failure( int statusCode, String message )
		{
			return new GitHubRepositoryResult( false, null, statusCode, message, false );
		}

		/** Fallo mientras se recuperaba un repositorio que YA existia. */
		static GitHubRepositoryResult existingFailure( String message )
		{
			return new GitHubRepositoryResult( false, null, 0, message, true );
		}

		static GitHubRepositoryResult existingFailure( int statusCode, String message )
		{
			return new GitHubRepositoryResult( false, null, statusCode, message, true );
		}
	}

	public record PrivateBackupSetupResult( boolean success, boolean alreadyLinked, boolean existingRemote, String message )
	{
		/** El servidor no llego siquiera a intentar enlazarse con GitHub. */
		static PrivateBackupSetupResult failure( String message )
		{
			return new PrivateBackupSetupResult( false, false, false, message );
		}

		/** Fallo durante el alta; existingRemote dice si el repositorio ya estaba alli. */
		static PrivateBackupSetupResult setupFailure( boolean existingRemote, String message )
		{
			return new PrivateBackupSetupResult( false, false, existingRemote, message );
		}

		/** El servidor ya estaba enlazado y el backup posterior fallo. */
		static PrivateBackupSetupResult alreadyLinkedFailure( String message )
		{
			return new PrivateBackupSetupResult( false, true, true, message );
		}

		/** El servidor ya estaba enlazado y su estado quedo confirmado en GitHub. */
		static PrivateBackupSetupResult alreadyLinked( String message )
		{
			return new PrivateBackupSetupResult( true, true, true, message );
		}

		/** Alta completada; existingRemote dice si se reutilizo un repositorio previo. */
		static PrivateBackupSetupResult created( boolean existingRemote, String message )
		{
			return new PrivateBackupSetupResult( true, false, existingRemote, message );
		}
	}

	/** @param failure por que no ha salido, o {@code null} si salio o si lo cuenta el mensaje */
	public record BackupPushResult( boolean success, int committedBatches, String message, app.Failure failure )
	{
		public BackupPushResult( boolean success, int committedBatches, String message )
		{
			this( success, committedBatches, message, null );
		}
	}

	// ---- FASE 2 — Alta del backup privado ----------------------------------

	/**
	 * Crea (o recupera) el repositorio privado de un servidor, hace el primer push
	 * verificado y marca los ficheros que son de esta máquina. Es síncrono por
	 * diseño: no debe llamarse desde el hilo de eventos de Swing.
	 *
	 * <p>Sin {@code hostAuthority} el backup se comporta como cualquier copia:
	 * antes de commitear nada se alinea con GitHub, porque respaldar una copia
	 * rancia es lo que convierte un desfase inocuo en una divergencia. Solo el
	 * flujo de hosting (lock en mano) debe pasar {@code true}.</p>
	 */
	public static PrivateBackupSetupResult configurePrivateBackup( Path repoDirectory, String repoName )
	{
		return configurePrivateBackup( repoDirectory, repoName, false );
	}

	public static PrivateBackupSetupResult configurePrivateBackup( Path repoDirectory, String repoName, boolean hostAuthority )
	{
		PrivateBackupSetupResult result;
		do
		{
			if( repoDirectory == null || !Files.isDirectory( repoDirectory ) )
			{
				result = PrivateBackupSetupResult.failure( tr( "The selected server folder is not accessible." ) );
				break;
			}
			if( repoName == null || repoName.isBlank() )
			{
				result = PrivateBackupSetupResult.failure( tr( "The server needs a valid repository name." ) );
				break;
			}
			if( !ensureBackupIgnoreFile( repoDirectory ) )
			{
				result = PrivateBackupSetupResult.failure( tr( "The backup exclusion file could not be prepared." ) );
				break;
			}

			Map<String, String> userData;
			try
			{
				userData = TokenStore.getSavedUserData();
			}
			catch( Exception invalidSession )
			{
				result = PrivateBackupSetupResult.failure( tr( "Sign into GitHub again before protecting this world." ) );
				break;
			}

			if( repoExistInPath( repoDirectory ) && hasRemoteOrigin( repoDirectory ) )
			{
				if( !setLocalIdentity( repoDirectory ) )
				{
					result = PrivateBackupSetupResult.alreadyLinkedFailure( tr( "The repository identity could not be configured." ) );
					break;
				}
				// Sin autoridad de host, alinear ANTES de respaldar: el backup de una
				// copia rancia convierte un desfase inocuo en divergencia y el rescate
				// del push jamas debe decidir contra el mundo confirmado (asi se piso
				// la sesion de otros peers el 29-ago-2026). Alinear trae el mundo de
				// GitHub y guarda los cambios locales en una rama snapshot
				if( !hostAuthority )
				{
					AlignmentResult alignment = alignWithRemote( repoDirectory );
					if( !alignment.ready() )
					{
						result = PrivateBackupSetupResult.alreadyLinkedFailure( alignment.message() );
						break;
					}
				}
				// ANTES del push, no despues. Estando al final, un backup que fallaba
				// se llevaba por delante la proteccion: la maquina cuyo respaldo no
				// pasa es justo la que necesita que su server.properties y su RAM
				// dejen de ensuciar el arbol, y se quedaba sin ella para siempre
				if( !protectMachineLocalFiles( repoDirectory ) )
				{
					result = PrivateBackupSetupResult.alreadyLinkedFailure(
							tr( "Local-only files could not be protected before the backup." ) );
					break;
				}
				BackupPushResult backup = commitAndPush( repoDirectory, false, hostAuthority );
				if( !backup.success() )
				{
					result = PrivateBackupSetupResult.alreadyLinkedFailure( backup.message() );
					break;
				}
				// Cero lotes no es un fallo: significa que GitHub ya tenia exactamente
				// lo que hay en disco
				String confirmation = backup.committedBatches() == 0
						? tr( "Private GitHub backup is linked and remote state was confirmed." )
						: backup.message();
				result = PrivateBackupSetupResult.alreadyLinked( confirmation );
				break;
			}

			// El preflight va ANTES de crear nada remoto: un mundo con un fichero de
			// mas de 100 MiB no debe dejar un repositorio vacio tirado en la cuenta.
			// Solo se recorre el disco en el alta: en un repo ya enlazado el preflight
			// lo hace commitAndPush y unicamente cuando hay cambios que subir
			GitBackupPreflight.Result preflight = GitBackupPreflight.inspect( repoDirectory );
			if( !preflight.safe() )
			{
				result = PrivateBackupSetupResult.failure( preflight.message() );
				break;
			}

			GitHubRepositoryResult remote = createRepoInGitHub( userData.get( "token" ), repoName );
			if( !remote.success() )
			{
				result = PrivateBackupSetupResult.setupFailure( remote.existing(), remote.message() );
				break;
			}
			if( !createRepoIfNotExistsInPath( repoDirectory ) )
			{
				result = PrivateBackupSetupResult.setupFailure( remote.existing(),
						tr( "The local Git repository could not be initialized." ) );
				break;
			}

			BackupPushResult initialBackup = linkLocalRepoToExternalResult( remote.cloneUrl(), repoDirectory );
			if( !initialBackup.success() )
			{
				String reason = remote.existing()
						? tr( "GitHub did not accept the copy. {0}", initialBackup.message() )
						: tr( "GitHub did not accept the copy. {0}", initialBackup.message() );
				result = PrivateBackupSetupResult.setupFailure( remote.existing(), reason );
				break;
			}
			if( !protectMachineLocalFiles( repoDirectory ) )
			{
				result = PrivateBackupSetupResult.setupFailure( remote.existing(),
						tr( "The world was pushed, but local-only files could not be protected." ) );
				break;
			}

			String linkNote = remote.existing() ? tr( "Linked to the repository that already existed." ) : tr( "Private repository created." );
			result = PrivateBackupSetupResult.created( remote.existing(), linkNote + " " + initialBackup.message() );
		} while( false );
		return result;
	}

	/**
	 * Deja las exclusiones del backup en {@code .git/info/exclude} y saca del
	 * {@code .gitignore} los bloques gestionados que hubiera escrito cualquier
	 * versión anterior de la aplicación.
	 *
	 * <p>Es idempotente y se puede llamar sin repositorio todavía: en ese caso
	 * sólo limpia el {@code .gitignore} y las reglas se escriben en la siguiente
	 * llamada, cuando el {@code .git} ya exista.</p>
	 */
	static boolean ensureBackupIgnoreFile( Path repoDirectory )
	{
		boolean result;
		try
		{
			// Las reglas viven en .git/info/exclude, que es LOCAL y no se versiona.
			// Cuando vivian en el .gitignore, ese fichero viajaba por el backup y lo
			// reescribia cada peer en cada arranque segun su version de la aplicacion:
			// dos versiones distintas producian contenidos distintos y el conflicto
			// estaba servido. Git respeta ambos ficheros igual, asi que no se pierde
			// nada y el .gitignore vuelve a ser del duenyo del servidor.
			result = writeManagedExcludes( repoDirectory ) && stripManagedBlockFromGitignore( repoDirectory );
		}
		catch( IOException ignoreFileFailure )
		{
			app.Log.event( "GIT_BACKUP", "No se pudieron escribir las exclusiones del backup en " + repoDirectory,
					ignoreFileFailure );
			result = false;
		}
		return result;
	}

	/**
	 * Escribe el bloque gestionado en {@code .git/info/exclude}, reemplazando el
	 * que hubiera de una versión anterior. Sin {@code .git} todavía no es un
	 * fallo: el alta llama a esto antes de crear el repositorio.
	 */
	private static boolean writeManagedExcludes( Path repoDirectory ) throws IOException
	{
		Path gitDirectory = repoDirectory.resolve( ".git" );
		if( !Files.isDirectory( gitDirectory ) )
			return true;

		Path excludeFile = gitDirectory.resolve( "info" ).resolve( "exclude" );
		List<String> original = Files.exists( excludeFile )
				? Files.readAllLines( excludeFile, StandardCharsets.UTF_8 )
				: new ArrayList<>();
		List<String> preserved = withoutManagedBlocks( original );
		if( !preserved.isEmpty() && !preserved.getLast().isBlank() )
			preserved.add( "" );
		preserved.addAll( BACKUP_IGNORE_LINES );

		Files.createDirectories( excludeFile.getParent() );
		Files.write( excludeFile, preserved, StandardCharsets.UTF_8 );
		return true;
	}

	/**
	 * Saca del {@code .gitignore} versionado los bloques gestionados de cualquier
	 * versión de la aplicación, y borra el fichero si no quedaba nada más suyo.
	 *
	 * @return true siempre que el fichero quede en un estado válido
	 */
	private static boolean stripManagedBlockFromGitignore( Path repoDirectory ) throws IOException
	{
		Path ignoreFile = repoDirectory.resolve( ".gitignore" );
		if( !Files.exists( ignoreFile ) )
			return true;

		List<String> original = Files.readAllLines( ignoreFile, StandardCharsets.UTF_8 );
		List<String> ownerRules = withoutManagedBlocks( original );
		if( ownerRules.equals( original ) )
			return true;

		// Todo lo que quedaba era nuestro: el fichero se borra en vez de dejar un
		// .gitignore vacio que el duenyo no ha pedido y que ademas viaja
		boolean nothingLeft = ownerRules.stream().allMatch( String::isBlank );
		if( nothingLeft )
			Files.deleteIfExists( ignoreFile );
		else
			Files.write( ignoreFile, ownerRules, StandardCharsets.UTF_8 );
		app.Log.event( "GIT_BACKUP", "Bloque gestionado retirado del .gitignore de " + repoDirectory );
		return true;
	}

	/** Devuelve las líneas ajenas al bloque gestionado, venga de la versión que venga. */
	private static List<String> withoutManagedBlocks( List<String> lines )
	{
		List<String> kept = new ArrayList<>();
		boolean insideManagedBlock = false;
		for( String line : lines )
		{
			if( !insideManagedBlock && MANAGED_BLOCK_START.matcher( line ).matches() )
			{
				insideManagedBlock = true;
				continue;
			}
			if( insideManagedBlock )
			{
				// El cierre puede faltar si alguien edito el fichero a mano: en ese
				// caso se traga hasta el final antes que dejar reglas nuestras sueltas
				if( MANAGED_BLOCK_END.matcher( line ).matches() )
					insideManagedBlock = false;
				continue;
			}
			kept.add( line );
		}
		// Sin dejar una cola de lineas en blanco donde estaba el bloque
		while( !kept.isEmpty() && kept.getLast().isBlank() )
			kept.removeLast();
		return kept;
	}

	static boolean protectMachineLocalFiles( Path repoDirectory )
	{
		boolean protectedFiles = protectMachineLocalFile( repoDirectory, Path.of( "server.properties" ) )
				&& protectMachineLocalFile( repoDirectory, Path.of( "user_jvm_args.txt" ) )
				// La reescribe ServerSideMap en cada arranque: trackeada, garantiza un
				// commit por arranque en cada peer y revierte el valor del duenyo
				&& protectMachineLocalFile( repoDirectory, Path.of( "config/bluemap/plugin.conf" ) );
		hideTrackedRuntimeFiles( repoDirectory );
		return protectedFiles;
	}

	/**
	 * Ficheros de runtime (mapa de BlueMap, caches de Fabric...) que quedaron
	 * TRACKEADOS de antes de excluirlos del backup: no se vuelven a subir, pero
	 * cada render los deja modificados y el arbol nunca esta limpio — y con el
	 * arbol sucio TODO rebase de recuperacion muere con UNCOMMITTED_CHANGES.
	 * Marcarlos como skip-worktree los saca del radar de git sin borrar nada.
	 *
	 * @return cuantos ficheros se ocultaron en esta pasada
	 */
	static int hideTrackedRuntimeFiles( Path repoDirectory )
	{
		int hidden = 0;
		try (Git git = Git.open( repoDirectory.toFile() ))
		{
			Status status = git.status().call();
			Set<String> dirty = new LinkedHashSet<>();
			dirty.addAll( status.getModified() );
			dirty.addAll( status.getMissing() );
			dirty.addAll( status.getChanged() );
			for( String relative : dirty )
			{
				if( !GitBackupPreflight.isRuntimeOnly( Path.of( relative ) ) )
					continue;
				if( setSkipWorktree( repoDirectory, Path.of( relative ), true ) )
					hidden++;
			}
			if( hidden > 0 )
				app.Log.event( "GIT_BACKUP", "Ocultados " + hidden + " ficheros de runtime trackeados en " + repoDirectory );
		}
		catch( Exception hideFailure )
		{
			// Es una limpieza oportunista: si falla, el backup sigue su curso
			app.Log.event( "GIT_BACKUP", "No se pudieron ocultar los ficheros de runtime en " + repoDirectory, hideFailure );
		}
		return hidden;
	}

	private static boolean protectMachineLocalFile( Path repoDirectory, Path relativePath )
	{
		boolean result;
		do
		{
			// Decidir por pertenencia al indice, no por existencia en disco: Forge crea
			// server.properties en el primer arranque, asi que el fichero puede existir
			// sin haberse indexado nunca (lo cubre .git/info/exclude). Pedir
			// setSkipWorktree sobre un fichero no indexado hacia que el backup de
			// parada entero reportase PUSH FAILED aun con todos los lotes confirmados.
			if( isTrackedInIndex( repoDirectory, relativePath ) )
			{
				result = setSkipWorktree( repoDirectory, relativePath, true );
				break;
			}

			Path exclude = repoDirectory.resolve( ".git/info/exclude" );
			try
			{
				Files.createDirectories( exclude.getParent() );
				List<String> lines = Files.exists( exclude ) ? Files.readAllLines( exclude ) : new ArrayList<>();
				String pattern = relativePath.toString().replace( '\\', '/' );
				if( !lines.contains( pattern ) )
				{
					lines.add( pattern );
					Files.write( exclude, lines );
				}
				result = true;
			}
			catch( IOException excludeFailure )
			{
				app.Log.event( "GIT_BACKUP", "No se pudo excluir " + relativePath + " en " + repoDirectory, excludeFailure );
				result = false;
			}
		} while( false );
		return result;
	}

	private static boolean isTrackedInIndex( Path repoDirectory, Path relativePath )
	{
		boolean result;
		try (Git git = Git.open( repoDirectory.toFile() ))
		{
			String indexPath = relativePath.toString().replace( '\\', '/' );
			result = git.getRepository().readDirCache().getEntry( indexPath ) != null;
		}
		catch( Exception indexFailure )
		{
			// Sin indice legible se asume no rastreado: la ruta alternativa
			// (.git/info/exclude) es inofensiva aunque sobre
			result = false;
		}
		return result;
	}

	// ---- FASE 3 — Repositorio local: init, identidad y flags ---------------

	public static boolean createRepoInPath( Path repoDirectory )
	{
		boolean result;
		do
		{
			Map<String, String> userdata;
			try
			{
				userdata = TokenStore.getSavedUserData();
			}
			catch( Exception invalidSession )
			{
				result = false;
				break;
			}

			try (Git git = Git.init().setDirectory( repoDirectory.toFile() ).call())
			{
				result = setLocalIdentity( git, userdata );
			}
			catch( Exception initFailure )
			{
				app.Log.event( "GIT_BACKUP", "No se pudo inicializar el repositorio en " + repoDirectory, initFailure );
				result = false;
			}
		} while( false );
		return result;
	}

	public static boolean createRepoIfNotExistsInPath( Path repoDirectory )
	{
		return repoExistInPath( repoDirectory ) || createRepoInPath( repoDirectory );
	}

	public static boolean repoExistInPath( Path repoDirectory )
	{
		boolean result;
		try (Git ignored = Git.open( repoDirectory.toFile() ))
		{
			result = true;
		}
		catch( IOException notARepository )
		{
			result = false;
		}
		return result;
	}

	public static boolean hasRemoteOrigin( Path repoDirectory )
	{
		boolean result;
		try (Git git = Git.open( repoDirectory.toFile() ))
		{
			String originUrl = git.getRepository().getConfig().getString( "remote", "origin", "url" );
			result = originUrl != null && !originUrl.isBlank();
		}
		catch( IOException notARepository )
		{
			result = false;
		}
		return result;
	}

	/** Resuelve "owner/repo" desde la URL de origin, o null si el servidor no está enlazado. */
	public static String remoteRepoFullName( Path repoDirectory )
	{
		String result;
		try (Git git = Git.open( repoDirectory.toFile() ))
		{
			String originUrl = git.getRepository().getConfig().getString( "remote", "origin", "url" );
			result = parseRepoFullName( originUrl );
		}
		catch( IOException notARepository )
		{
			result = null;
		}
		return result;
	}

	/** Acepta tanto la forma https como la ssh, con o sin sufijo .git. */
	static String parseRepoFullName( String originUrl )
	{
		String result;
		do
		{
			if( originUrl == null || originUrl.isBlank() )
			{
				result = null;
				break;
			}
			Matcher matcher = Pattern.compile( "github\\.com[:/]([^/:]+)/([^/:]+?)(?:\\.git)?/?$" ).matcher( originUrl.trim() );
			if( !matcher.find() )
			{
				result = null;
				break;
			}
			result = matcher.group( 1 ) + "/" + matcher.group( 2 );
		} while( false );
		return result;
	}

	public static void removeRemoteOrigin( Path repoDirectory )
	{
		try (Git git = Git.open( repoDirectory.toFile() ))
		{
			StoredConfig config = git.getRepository().getConfig();
			config.unsetSection( "remote", "origin" );
			config.save();
		}
		catch( Exception unlinkFailure )
		{
			app.Log.event( "GIT_BACKUP", "No se pudo quitar el remoto origin de " + repoDirectory, unlinkFailure );
		}
	}

	public static boolean linkLocalRepoToExternal( String cloneUrl, String token, Path repoDirectory )
	{
		return linkLocalRepoToExternalResult( cloneUrl, repoDirectory ).success();
	}

	private static BackupPushResult linkLocalRepoToExternalResult( String cloneUrl, Path repoDirectory )
	{
		BackupPushResult result;
		do
		{
			Map<String, String> userdata;
			try
			{
				userdata = TokenStore.getSavedUserData();
			}
			catch( Exception invalidSession )
			{
				result = new BackupPushResult( false, 0, tr( "Sign into GitHub again before retrying." ) );
				break;
			}

			try (Git git = Git.open( repoDirectory.toFile() ))
			{
				if( cloneUrl == null || cloneUrl.isBlank() )
				{
					result = new BackupPushResult( false, 0, tr( "GitHub did not provide a repository URL." ) );
					break;
				}
				if( !setLocalIdentity( git, userdata ) )
				{
					result = new BackupPushResult( false, 0, tr( "The local Git identity could not be configured." ) );
					break;
				}

				StoredConfig config = git.getRepository().getConfig();
				config.setString( "remote", "origin", "url", cloneUrl );
				config.setString( "remote", "origin", "fetch", "+refs/heads/*:refs/remotes/origin/*" );
				config.save();
			}
			catch( Exception linkFailure )
			{
				app.Log.event( "GIT_BACKUP", "No se pudo enlazar " + repoDirectory + " con GitHub", linkFailure );
				result = new BackupPushResult( false, 0, tr( "The local repository could not be linked to GitHub." ) );
				break;
			}

			// El primer backup va fuera del try: el repositorio debe estar cerrado
			// antes de que commitAndPush lo vuelva a abrir
			result = commitAndPush( repoDirectory, false );
		} while( false );
		return result;
	}

	/*
	 * Writes the identity of the account signed into the application into the LOCAL configuration of the repository (.git/config).
	 * The local configuration takes precedence over the user's global ~/.gitconfig, so the commits made by this application are
	 * always signed with the application account, and the git identity of the machine is neither inherited nor modified.
	 */
	public static boolean setLocalIdentity( Git git, Map<String, String> userdata )
	{
		boolean result;
		do
		{
			try
			{
				if( userdata == null || isBlank( userdata.get( "nickname" ) ) || isBlank( userdata.get( "email" ) ) )
				{
					result = false;
					break;
				}
				StoredConfig config = git.getRepository().getConfig();
				config.setString( "user", null, "name", userdata.get( "nickname" ) );
				config.setString( "user", null, "email", userdata.get( "email" ) );
				config.save();
				result = true;
			}
			catch( Exception identityFailure )
			{
				app.Log.event( "GIT_AUTH", "No se pudo escribir la identidad local de Git", identityFailure );
				result = false;
			}
		} while( false );
		return result;
	}

	public static boolean setLocalIdentity( Path repoDirectory )
	{
		boolean result;
		do
		{
			Map<String, String> userdata;
			try
			{
				userdata = TokenStore.getSavedUserData();
			}
			catch( Exception invalidSession )
			{
				result = false;
				break;
			}

			try (Git git = Git.open( repoDirectory.toFile() ))
			{
				result = setLocalIdentity( git, userdata );
			}
			catch( Exception openFailure )
			{
				app.Log.event( "GIT_BACKUP", "No se pudo abrir el repositorio " + repoDirectory, openFailure );
				result = false;
			}
		} while( false );
		return result;
	}

	public static boolean setSkipWorktree( Path repoDirectory, Path filePath, boolean shouldSkip )
	{
		boolean result;
		try (Git git = Git.open( repoDirectory.toFile() ))
		{
			result = setSkipWorktree( git, repoDirectory, filePath, shouldSkip );
		}
		catch( Exception openFailure )
		{
			app.Log.event( "GIT_BACKUP", "No se pudo abrir el repositorio " + repoDirectory, openFailure );
			result = false;
		}
		return result;
	}

	private static boolean setSkipWorktree( Git git, Path repoDirectory, Path filePath, boolean shouldSkip )
	{
		boolean result;
		do
		{
			Path absoluteRepo = repoDirectory.toAbsolutePath().normalize();
			Path absoluteFile = filePath.isAbsolute()
					? filePath.toAbsolutePath().normalize()
					: absoluteRepo.resolve( filePath ).normalize();
			// Un fichero fuera del repositorio jamas debe tocar su indice
			if( !absoluteFile.startsWith( absoluteRepo ) )
			{
				result = false;
				break;
			}
			// Nada que marcar todavia: no es un error, el fichero puede aparecer luego
			if( !Files.exists( absoluteFile ) )
			{
				result = true;
				break;
			}

			String relativePath = absoluteRepo.relativize( absoluteFile ).toString().replace( '\\', '/' );
			Repository repo = git.getRepository();

			DirCache cache = null;
			try
			{
				if( repo.readDirCache().getEntry( relativePath ) == null )
				{
					result = false;
					break;
				}
				cache = repo.lockDirCache();
				DirCacheEditor editor = cache.editor();
				editor.add( new DirCacheEditor.PathEdit( relativePath )
				{
					@Override
					public void apply( DirCacheEntry entry )
					{
						// JGit expone el bit skip-worktree como solo lectura. Assume-valid es
						// su flag local equivalente y mantiene estos ficheros rastreados pero
						// especificos de la maquina fuera de status/add/commit, sin necesitar
						// el Git nativo instalado.
						entry.setAssumeValid( shouldSkip );
					}
				} );
				editor.commit();
				result = true;
			}
			catch( Exception indexFailure )
			{
				app.Log.event( "GIT_BACKUP", "No se pudo marcar " + relativePath + " en el indice", indexFailure );
				result = false;
			}
			finally
			{
				// El lock del indice se suelta pase lo que pase: dejarlo tomado deja el
				// repositorio inutilizable para cualquier operacion posterior
				if( cache != null )
					cache.unlock();
			}
		} while( false );
		return result;
	}

	// ---- FASE 4 — API de GitHub: repos, invitaciones y colaboradores -------

	public static GitHubRepositoryResult createRepoInGitHub( String token, String repoName )
	{
		GitHubRepositoryResult result;
		do
		{
			String json;
			try
			{
				json = JSON_MAPPER.createObjectNode().put( "name", repoName ).put( "private", true ).toString();
			}
			catch( Exception serializationFailure )
			{
				result = GitHubRepositoryResult.failure( tr( "The repository request could not be created." ) );
				break;
			}

			HttpRequest request = HttpRequest.newBuilder()
					.uri( URI.create( githubApiBase() + "/user/repos" ) )
					.POST( HttpRequest.BodyPublishers.ofString( json ) )
					.timeout( REQUEST_TIMEOUT )
					.header( "Authorization", "Bearer " + token )
					.header( "User-Agent", "Peer_To_Peer_Minecraft_Server_System/1.0" )
					.header( "Accept", "application/vnd.github+json" )
					.header( "Content-Type", "application/json" )
					.header( "X-GitHub-Api-Version", "2022-11-28" )
					.build();

			HttpResponse<String> response;
			try
			{
				response = HTTP_CLIENT.send( request, HttpResponse.BodyHandlers.ofString() );
			}
			catch( Exception requestFailure )
			{
				result = GitHubRepositoryResult.failure( tr( "GitHub could not be reached. Check the connection and try again." ) );
				break;
			}

			// Un 401 significa token muerto: se cierra la sesion aqui para que la UI
			// pida credenciales nuevas en vez de reintentar en bucle
			if( response.statusCode() == 401 )
				TokenStore.invalidateSession();

			if( response.statusCode() == 201 )
			{
				result = repositoryResultFromBody( response.body(), response.statusCode(), false );
				break;
			}

			if( response.statusCode() == 422 )
			{
				// 422 = el nombre ya existe en la cuenta. Se intenta reutilizar ese
				// repositorio; si no se puede, cae al mensaje de error de GitHub
				GitHubRepositoryResult existing = null;
				try
				{
					Map<String, String> userData = TokenStore.getSavedUserData();
					existing = getExistingRepository( token, userData.get( "nickname" ), repoName );
				}
				catch( Exception invalidSession )
				{
					// Sin sesion no hay a quien preguntarle por el repositorio existente
				}
				if( existing != null && existing.success() )
				{
					result = existing;
					break;
				}
			}

			result = GitHubRepositoryResult.failure( response.statusCode(), githubErrorMessage( response ) );
		} while( false );
		return result;
	}

	private static GitHubRepositoryResult getExistingRepository( String token, String owner, String repoName )
	{
		GitHubRepositoryResult result;
		do
		{
			String url = githubApiBase() + "/repos/" + encodePathSegment( owner ) + "/" + encodePathSegment( repoName );
			HttpRequest request = authenticatedRequest( url, token ).GET().build();
			try
			{
				HttpResponse<String> response = HTTP_CLIENT.send( request, HttpResponse.BodyHandlers.ofString() );
				if( response.statusCode() == 401 )
					TokenStore.invalidateSession();
				if( response.statusCode() == 200 )
				{
					result = repositoryResultFromBody( response.body(), response.statusCode(), true );
					break;
				}
				result = GitHubRepositoryResult.existingFailure( response.statusCode(), githubErrorMessage( response ) );
			}
			catch( Exception requestFailure )
			{
				result = GitHubRepositoryResult.existingFailure( tr( "The existing repository could not be checked." ) );
			}
		} while( false );
		return result;
	}

	private static GitHubRepositoryResult repositoryResultFromBody( String body, int statusCode, boolean existing )
	{
		GitHubRepositoryResult result;
		try
		{
			JsonNode json = JSON_MAPPER.readTree( body );
			String cloneUrl = json.path( "clone_url" ).asText( null );
			// Sin clone_url el repositorio es inservible aunque GitHub diga 201
			if( cloneUrl == null || cloneUrl.isBlank() )
				throw new IOException( "clone_url missing" );
			result = existing
					? GitHubRepositoryResult.existingLinked( cloneUrl, statusCode )
					: GitHubRepositoryResult.created( cloneUrl, statusCode );
		}
		catch( Exception invalidBody )
		{
			String message = tr( "GitHub returned an invalid repository response." );
			result = existing
					? GitHubRepositoryResult.existingFailure( statusCode, message )
					: GitHubRepositoryResult.failure( statusCode, message );
		}
		return result;
	}

	/** Prefiere el motivo que da GitHub; si el cuerpo no es su JSON de error, queda el código. */
	private static String githubErrorMessage( HttpResponse<String> response )
	{
		String result = tr( "GitHub error {0}.", response.statusCode() );
		try
		{
			String message = JSON_MAPPER.readTree( response.body() ).path( "message" ).asText();
			if( !message.isBlank() )
				result = tr( "GitHub error {0}: {1}", response.statusCode(), message );
		}
		catch( Exception unreadableBody )
		{
			// Cuerpo no JSON (una pagina de error de proxy, por ejemplo): vale el generico
		}
		return result;
	}

	public static Map<String, String> convertJsonStringToMap( String json )
	{
		Map<String, String> responseMap = new HashMap<>();
		String withoutBraces = json.replaceAll( "[{|}]", "" );
		for( String keyValueLine : withoutBraces.split( ",\"" ) )
		{
			String[] cells = keyValueLine.split( "\":" );
			responseMap.put( cells[0].replace( '"', ' ' ).trim(), cells[1].replace( '"', ' ' ).trim() );
		}
		return responseMap;
	}

	public static List<Map<String, Object>> convertJsonStringToMapJson( String json )
	{
		List<Map<String, Object>> result;
		ObjectMapper mapper = new ObjectMapper();
		try
		{
			result = mapper.readValue( json, new TypeReference<>()
			{
			} );
		}
		catch( Exception invalidJson )
		{
			result = null;
		}
		return result;
	}

	/** Invita al usuario indicado al repositorio del servidor abierto ahora mismo. */
	/** Quien puede abrir un mundo, el dueño incluido. Vacia si GitHub no lo dice. */
	public static List<String> peopleOf( String repoFullName )
	{
		List<String> result = new ArrayList<>();
		try
		{
			String token                  = TokenStore.getSavedUserData().get( "token" );
			String url                    = githubApiBase() + "/repos/" + HostLock.encodedRepo( repoFullName ) + "/collaborators?per_page=100";
			HttpResponse<String> response = HTTP_CLIENT.send( authenticatedRequest( url, token ).GET().build(), HttpResponse.BodyHandlers.ofString() );
			if( response.statusCode() == 200 )
			{
				for( JsonNode person : JSON_MAPPER.readTree( response.body() ) )
					result.add( person.path( "login" ).asText() );
			}
		}
		catch( Exception unanswered )
		{
			// Es informativo: sin respuesta se queda la frase de siempre
			app.Log.event( "GIT_AUTH", "No se pudo saber quien puede abrir " + repoFullName, unanswered );
		}
		return result;
	}

	public static boolean inviteHostingUser( String username )
	{
		boolean result;
		try
		{
			Map<String, String> userData = TokenStore.getSavedUserData();
			// El repositorio real del mundo: con «mi cuenta / nombre de la carpeta» la
			// invitacion fallaba en cuanto el mundo era de otro o la carpeta tenia otro nombre
			String[] repository = remoteRepoFullName( MainFrame.serverOpenedDirectory.toPath() ).split( "/", 2 );
			result = inviteHostingUser( userData.get( "token" ), repository[0], repository[1], username );
		}
		catch( Exception invalidSession )
		{
			Dialogs.error( tr( "Something went wrong, try again." ) );
			result = false;
		}
		return result;
	}

	public static boolean inviteHostingUser( String token, String owner, String repo, String username )
	{
		boolean result;
		do
		{
			// Permiso push, no admin: un invitado juega y hostea, pero no puede
			// borrar el repositorio del mundo
			String json = """
					{
						"permission": "push"
					}
					""";

			String collaboratorUrl = githubApiBase() + "/repos/" + encodePathSegment( owner ) + "/" + encodePathSegment( repo )
					+ "/collaborators/" + encodePathSegment( username );
			HttpRequest request = authenticatedRequest( collaboratorUrl, token )
					.PUT( HttpRequest.BodyPublishers.ofString( json ) )
					.header( "Content-Type", "application/json" )
					.build();

			HttpResponse<String> response;
			try
			{
				response = HTTP_CLIENT.send( request, HttpResponse.BodyHandlers.ofString() );
			}
			catch( Exception requestFailure )
			{
				Dialogs.error( tr( "Something went wrong, try again." ) );
				result = false;
				break;
			}

			if( response.statusCode() == 401 )
				TokenStore.invalidateSession();
			// 201 = invitacion creada, 204 = ya era colaborador
			result = response.statusCode() == 201 || response.statusCode() == 204;
		} while( false );
		return result;
	}

	public static List<Map<String, Object>> getAllPendingInvitations()
	{
		List<Map<String, Object>> result;
		do
		{
			String token;
			try
			{
				token = TokenStore.getSavedUserData().get( "token" );
			}
			catch( Exception invalidSession )
			{
				result = null;
				break;
			}

			HttpRequest request = authenticatedRequest( githubApiBase() + "/user/repository_invitations", token )
					.GET()
					.build();
			HttpResponse<String> response;
			try
			{
				response = HTTP_CLIENT.send( request, HttpResponse.BodyHandlers.ofString() );
			}
			catch( Exception requestFailure )
			{
				Dialogs.error( tr( "Something went wrong, try again." ) );
				result = null;
				break;
			}

			if( response.statusCode() == 401 )
				TokenStore.invalidateSession();
			if( response.statusCode() != 200 )
			{
				result = null;
				break;
			}

			try
			{
				result = JSON_MAPPER.readValue( response.body(), new TypeReference<>()
				{
				} );
			}
			catch( Exception invalidBody )
			{
				result = null;
			}
		} while( false );
		return result;
	}

	public static boolean acceptInvitationById( long id )
	{
		boolean result;
		do
		{
			String token;
			try
			{
				token = TokenStore.loadToken();
			}
			catch( Exception invalidSession )
			{
				result = false;
				break;
			}

			HttpRequest request = authenticatedRequest( githubApiBase() + "/user/repository_invitations/" + id, token )
					.method( "PATCH", HttpRequest.BodyPublishers.noBody() )
					.build();

			HttpResponse<String> response;
			try
			{
				response = HTTP_CLIENT.send( request, HttpResponse.BodyHandlers.ofString() );
			}
			catch( Exception requestFailure )
			{
				result = false;
				break;
			}

			if( response.statusCode() == 401 )
				TokenStore.invalidateSession();
			// Cualquier 2xx cuenta como aceptada
			boolean accepted = Integer.toString( response.statusCode() ).startsWith( "2" );
			result = accepted;
		} while( false );
		return result;
	}

	public static void saveRepoJoined( String repo )
	{
		do
		{
			Map<String, String> userData;
			try
			{
				userData = TokenStore.getSavedUserData();
			}
			catch( Exception invalidSession )
			{
				Dialogs.error( tr( "The GitHub session has expired. Sign in again." ) );
				break;
			}

			String nickname = userData.get( "nickname" );
			Path joinedRepos = joinedReposPath();
			Properties props = new Properties();
			// La lista se guarda por usuario: en una maquina compartida cada cuenta ve
			// solo los mundos a los que ella se unio
			String propertyName = "joined_repos_by_" + nickname;
			try
			{
				Files.createDirectories( joinedRepos.getParent() );
				if( Files.exists( joinedRepos ) )
				{
					try (FileInputStream in = new FileInputStream( joinedRepos.toFile() ))
					{
						props.load( in );
					}
				}

				// LinkedHashSet: sin duplicados y conservando el orden de union
				Set<String> repos = new LinkedHashSet<>();
				String previousValue = props.getProperty( propertyName, "" );
				if( !previousValue.isBlank() )
					repos.addAll( Arrays.asList( previousValue.split( "," ) ) );
				repos.add( repo );
				props.setProperty( propertyName, String.join( ",", repos ) );

				try (FileOutputStream out = new FileOutputStream( joinedRepos.toFile() ))
				{
					props.store( out, "Updated joined repos by users." );
				}
			}
			catch( IOException writeFailure )
			{
				app.Log.event( "GIT_BACKUP", "No se pudo guardar la lista de repos unidos en " + joinedRepos, writeFailure );
				Dialogs.error( tr( "A file could not be read or written: {0}", joinedRepos ) );
			}
		} while( false );
	}

	public static List<String> getRepoJoined()
	{
		List<String> result = null;
		do
		{
			Path joinedRepos = joinedReposPath();
			if( !(Files.exists( joinedRepos )) )
				break;

			Properties props = new Properties();
			try (FileInputStream in = new FileInputStream( joinedRepos.toFile() ))
			{
				Map<String, String> userData = TokenStore.getSavedUserData();

				props.load( in );
				String propertyName = "joined_repos_by_" + userData.get( "nickname" );
				if( props.containsKey( propertyName ) )
				{
					String[] reposArray = props.getProperty( propertyName ).split( "," );
					result = Arrays.asList( reposArray );
				}
			}
			catch( IOException readFailure )
			{
				Dialogs.error( tr( "A file could not be read or written: {0}", joinedRepos ) );
			}
			catch( Exception invalidSession )
			{
				Dialogs.error( tr( "The GitHub session has expired. Sign in again." ) );
			}
		} while( false );
		return result;
	}

	// ---- FASE 5 — Clonado y backup por lotes -------------------------------

	public static boolean cloneRepoInPath( Path clonePath, String repoFullName )
	{
		return cloneRepoFromUrl( clonePath, "https://github.com/%s.git".formatted( repoFullName ) );
	}

	static boolean cloneRepoFromUrl( Path clonePath, String cloneUrl )
	{
		try
		{
			return cloneRepoFromUrlInternal( clonePath, cloneUrl );
		}
		finally
		{
			app.TransferProgress.done();
		}
	}

	private static boolean cloneRepoFromUrlInternal( Path clonePath, String cloneUrl )
	{
		boolean result;
		do
		{
			Map<String, String> userdata;
			try
			{
				userdata = TokenStore.getSavedUserData();
			}
			catch( Exception invalidSession )
			{
				Dialogs.error( tr( "The GitHub session has expired. Sign in again." ) );
				result = false;
				break;
			}

			UsernamePasswordCredentialsProvider credentials = new UsernamePasswordCredentialsProvider( userdata.get( "nickname" ),
					userdata.get( "token" ) );

			try (Git git = Git.cloneRepository()
					.setURI( cloneUrl )
					.setDirectory( clonePath.toFile() )
					.setCredentialsProvider( credentials )
					// Solo el mundo de ahora, no los meses de respaldos que hay detras.
					// La historia de un mundo vivo crece cientos de MB por dia de juego
					// y quien se une no necesita ni uno: sin esto, unirse a un servidor
					// con unas semanas encima se vuelve inviable
					.setDepth( 1 )
					.setTimeout( CLONE_TIMEOUT_SECONDS )
					// Clonar un mundo son minutos y muchos megas: sin barra, el
					// usuario no sabe si esta pasando algo o se ha colgado
					.setProgressMonitor( app.TransferProgress.monitorFor( tr( "Downloading world" ) ) )
					.call())
			{
				if( !setLocalIdentity( git, userdata ) )
				{
					result = false;
					break;
				}
				// Los ficheros de esta maquina se marcan ya en el clonado: si no, el
				// primer backup del invitado subiria el server.properties del host
				if( !setSkipWorktree( git, clonePath, Path.of( "server.properties" ), true ) )
				{
					result = false;
					break;
				}
				if( !setSkipWorktree( git, clonePath, Path.of( "user_jvm_args.txt" ), true ) )
				{
					result = false;
					break;
				}
				result = true;
			}
			catch( Exception cloneFailure )
			{
				app.Log.event( "GIT_BACKUP", "No se pudo clonar " + cloneUrl + " en " + clonePath, cloneFailure );
				Dialogs.error( tr( "The world could not be downloaded" ), tr( "GitHub cut the download or {0} cannot be written. Try again.", clonePath ) );
				result = false;
			}
		} while( false );
		return result;
	}

	public static boolean autoCommitAndPush()
	{
		return autoCommitAndPush( false );
	}

	public static boolean autoCommitAndPush( boolean isServerStopping )
	{
		// Solo se llama con el server de esta maquina corriendo o recien parado:
		// es EL host activo y su estado manda sobre el remoto
		return MainFrame.serverOpenedDirectory != null
				&& commitAndPush( MainFrame.serverOpenedDirectory.toPath(), isServerStopping, true ).success();
	}

	/**
	 * Commitea y sube el servidor seleccionado en lotes acotados y verificados.
	 *
	 * <p>Primero se empuja un HEAD pendiente con el árbol limpio, que es como se
	 * reanuda un lote commiteado durante un fallo de red anterior. Cada commit
	 * siguiente se queda por debajo de 256 MiB de entrada sin comprimir y se
	 * confirma contra GitHub antes de crear el siguiente.</p>
	 *
	 * <p>Salidas múltiples a propósito: el bucle de lotes debe poder abandonar en
	 * cuanto GitHub rechaza uno, informando de cuántos quedaron confirmados.</p>
	 */
	public static synchronized BackupPushResult commitAndPush( Path repoDirectory, boolean isServerStopping )
	{
		// Por defecto SIN autoridad de host: ante la duda, un backup jamas debe
		// poder decidir contra el mundo confirmado en GitHub
		return commitAndPush( repoDirectory, isServerStopping, false );
	}

	private static PushCheckResult pushAndNote( Git git, UsernamePasswordCredentialsProvider credentials, boolean hostAuthority )
			throws GitAPIException
	{
		PushCheckResult result = pushAndCheckDetailed( git, credentials, hostAuthority );
		if( result.aside() != null )
		{
			// Si la nuestra entro, es una noticia; si no, el mundo ya no es nuestro
			String notice = result.aside();
			if( result.success() )
				app.WorldHealth.current().raise( app.WorldHealth.Kind.OTHER_COPY, app.WorldHealth.Severity.NOTICE,
						app.WorldHealth.Remedy.UNDERSTOOD, () -> notice );
			else
				app.WorldHealth.current().raise( app.WorldHealth.Kind.NOT_THE_HOST, app.WorldHealth.Severity.SERIOUS,
						app.WorldHealth.Remedy.STOP_WORLD, () -> notice );
		}
		return result;
	}

	public static synchronized BackupPushResult commitAndPush( Path repoDirectory, boolean isServerStopping, boolean hostAuthority )
	{
		// La barra de progreso se apaga pase lo que pase: salidas tempranas,
		// fallos de red o exito. El cuerpo real tiene varios returns
		try
		{
			if( repoDirectory != null && app.WorldFileGuard.isPending( repoDirectory ) )
			{
				app.Failure stillThere = settleChangedFiles( repoDirectory );
				if( stillThere != null )
					return new BackupPushResult( false, 0, notPutBack( stillThere ), stillThere );
			}
			BackupPushResult result = commitAndPushInternal( repoDirectory, isServerStopping, hostAuthority );
			// Venga de donde venga la copia (jugando, al parar, al reintentar), si GitHub la
			// tiene ya no hay nada que avisar de este mundo
			boolean isOpenWorld = MainFrame.serverOpenedDirectory != null && MainFrame.serverOpenedDirectory.toPath().equals( repoDirectory );
			if( result.success() && isOpenWorld )
			{
				app.WorldHealth.current().copied();
				app.WorldHealth.current().settle( app.WorldHealth.Kind.NOT_THE_HOST );
			}
			return result;
		}
		finally
		{
			app.TransferProgress.done();
		}
	}

	private static BackupPushResult commitAndPushInternal( Path repoDirectory, boolean isServerStopping, boolean hostAuthority )
	{
		if( repoDirectory == null || !Files.isDirectory( repoDirectory ) )
		{
			return new BackupPushResult( false, 0, tr( "The selected server folder is not accessible." ) );
		}
		if( !ensureBackupIgnoreFile( repoDirectory ) )
		{
			return new BackupPushResult( false, 0, tr( "The backup exclusion file could not be updated." ) );
		}
		Map<String, String> userdata;
		try
		{
			userdata = TokenStore.getSavedUserData();
		}
		catch( Exception invalidSession )
		{
			return new BackupPushResult( false, 0, tr( "The GitHub session is invalid. Sign in again and retry." ),
					app.Failure.SESSION_EXPIRED );
		}

		UsernamePasswordCredentialsProvider credentials = new UsernamePasswordCredentialsProvider( userdata.get( "nickname" ),
				userdata.get( "token" ) );

		// Una carpeta a medias tiene en el disco una mezcla de dos partidas: no es un
		// mundo que copiar, tenga quien tenga el candado
		try (Git git = Git.open( repoDirectory.toFile() ))
		{
			WorldCopies.finishInterrupted( git );
		}
		catch( org.eclipse.jgit.errors.RepositoryNotFoundException firstTime )
		{
			// Todavia no hay repositorio: no hay nada a medias
		}
		catch( Exception halfway )
		{
			app.Log.event( "GIT_BACKUP", "No se pudo deshacer una vuelta a mitad en " + repoDirectory, halfway );
			return new BackupPushResult( false, 0, WorldCopies.halfway( halfway ), app.Failure.of( halfway ) );
		}
		if( hasInterruptedRebase( repoDirectory ) )
		{
			return new BackupPushResult( false, 0,
					tr( "Endershare was closed while it was copying this world. Download the latest copy first; yours is kept aside." ) );
		}

		// Puerta ANTES de commitear nada: con historias ya divergentes, crear el
		// commit es lo que hace irreversible el problema. Un commit local que
		// GitHub no puede aceptar deja al peer fuera para siempre, porque un mundo
		// binario no se puede rebasar. Sin commit, basta con rescatar y seguir
		SyncState gateState = syncState( repoDirectory );
		// El host activo si sigue: su mundo se une encima del otro sin mezclar
		// ficheros (joinWithoutTouchingTheWorld), y lo ajeno queda en su rama
		if( gateState == SyncState.DIVERGED && !hostAuthority )
		{
			app.Log.event( "GIT_BACKUP", "Respaldo detenido: la copia de " + repoDirectory + " diverge de GitHub" );
			return new BackupPushResult( false, 0,
					tr( "This copy of the world and the one on GitHub have grown apart, so nothing was copied. Yours is safe on this computer." ) );
		}
		// Ir por DETRAS sin ser el host activo es la antesala del mismo problema:
		// commitear aqui crea la divergencia y el rescate del push resolveria los
		// conflictos contra el mundo confirmado. Solo el host activo tiene esa
		// autoridad; cualquier otra copia debe alinearse antes de respaldar
		if( gateState == SyncState.BEHIND && !hostAuthority )
		{
			app.Log.event( "GIT_BACKUP",
					"Respaldo detenido: " + repoDirectory + " va por detras de GitHub y esta maquina no es el host activo" );
			return new BackupPushResult( false, 0,
					tr( "GitHub has a newer world than this copy, so nothing was copied. Download the latest copy first; your changes are kept aside." ) );
		}

		try (Git git = Git.open( repoDirectory.toFile() ))
		{
			if( !setLocalIdentity( git, userdata ) )
			{
				return new BackupPushResult( false, 0, tr( "The local Git identity could not be configured." ) );
			}

			Status status = git.status().call();
			// Un push fallido deja el arbol limpio con uno o mas commits locales
			// pendientes. Hay que confirmarlos antes de reportar como salvado un mundo
			// "sin cambios". Con ficheros sucios se commitea primero, para que un push
			// rechazado deje igualmente un arbol limpio que se pueda pull/merge y
			// reintentar sin perder datos.
			if( status.isClean() && git.getRepository().resolve( "HEAD" ) != null )
			{
				PushCheckResult pending = pushAndNote( git, credentials, hostAuthority );
				if( !pending.success() )
					return new BackupPushResult( false, 0, pending.message() );
			}

			Set<String> changedPaths = backupPaths( status );
			if( changedPaths.isEmpty() )
			{
				return new BackupPushResult( true, 0, tr( "GitHub already has the latest confirmed world state." ) );
			}

			// El preflight recorre el disco entero (stat de cada fichero del mundo):
			// solo se paga cuando de verdad hay algo que subir. Un arranque con el
			// arbol limpio se ahorra el recorrido completo
			GitBackupPreflight.Result preflight = GitBackupPreflight.inspect( repoDirectory );
			if( !preflight.safe() )
				return new BackupPushResult( false, 0, preflight.message(), app.Failure.DOES_NOT_FIT );

			Map<String, GitBackupPreflight.FileEntry> existingFiles = new HashMap<>();
			for( GitBackupPreflight.FileEntry file : preflight.files() )
			{
				existingFiles.put( portablePath( file.relativePath() ), file );
			}

			// Un fichero cambiado que el preflight no peso (borrado, por ejemplo) entra
			// con tamano 0: sigue necesitando su sitio en un lote
			List<GitBackupPreflight.FileEntry> changedFiles = new ArrayList<>();
			for( String changedPath : changedPaths )
			{
				GitBackupPreflight.FileEntry file = existingFiles.get( changedPath );
				if( file != null )
					changedFiles.add( file );
				else
					changedFiles.add( new GitBackupPreflight.FileEntry( Path.of( changedPath ), 0 ) );
			}
			changedFiles.sort( Comparator.comparing( file -> portablePath( file.relativePath() ) ) );

			List<List<GitBackupPreflight.FileEntry>> batches = GitBackupPreflight.batches( changedFiles );
			int committedBatches = 0;
			for( int index = 0; index < batches.size(); index++ )
			{
				List<GitBackupPreflight.FileEntry> batch = batches.get( index );
				var add = git.add();
				boolean hasExistingFiles = false;
				for( GitBackupPreflight.FileEntry file : batch )
				{
					String relative = portablePath( file.relativePath() );
					if( Files.exists( repoDirectory.resolve( file.relativePath() ) ) )
					{
						add.addFilepattern( relative );
						hasExistingFiles = true;
					}
					else if( status.getMissing().contains( relative ) )
					{
						git.rm().addFilepattern( relative ).call();
					}
				}
				if( hasExistingFiles )
					add.call();

				Status staged = git.status().call();
				if( !hasStagedChanges( staged ) )
					continue;

				String reason = isServerStopping ? " after clean server stop" : "";
				git.commit()
						.setAuthor( userdata.get( "nickname" ), userdata.get( "email" ) )
						.setCommitter( userdata.get( "nickname" ), userdata.get( "email" ) )
						.setMessage( "World backup %d/%d by %s on %s%s".formatted(
								index + 1, batches.size(), userdata.get( "email" ), LocalDate.now(), reason ) )
						.call();
				committedBatches++;

				// Verificar lote a lote: sin esto, un fallo de red al final dejaria
				// commits locales que el usuario cree subidos
				PushCheckResult pushed = pushAndNote( git, credentials, hostAuthority );
				if( !pushed.success() )
				{
					return new BackupPushResult( false, committedBatches,
							tr( "Part {0} of {1} did not get to GitHub. {2}", index + 1, batches.size(), pushed.message() ) );
				}
			}

			return new BackupPushResult( true, committedBatches,
					tr( "World copied to GitHub ({0})", GitBackupPreflight.humanSize( preflight.totalBytes() ) ) );
		}
		catch( Exception backupFailure )
		{
			app.Log.event( "GIT_BACKUP", "El backup de " + repoDirectory + " no pudo completarse", backupFailure );
			app.Failure failure = app.Failure.of( backupFailure );
			return new BackupPushResult( false, 0,
					(tr( "The copy could not be finished: {0}.", failure.what() ) + " " + failure.todo()).trim(), failure );
		}
	}

	/** @param aside aviso de que otra copia ha llegado a GitHub mientras tanto, o {@code null} */
	private record PushCheckResult( boolean success, String message, boolean nonFastForward, String aside )
	{
	}

	/** Ciclos de fetch+union+push ante un remoto que avanza mientras subimos. */
	private static final int PUSH_RECOVERY_ATTEMPTS = 3;
	/** Prefijo de las ramas donde queda la copia de otro ordenador que no se ha podido unir. */
	static final String OTHER_COPY_PREFIX = "other-copy-";

	/**
	 * Empuja y, cuando el remoto ha avanzado mientras tanto, une lo ajeno sin
	 * tocar el disco y reintenta hasta {@link #PUSH_RECOVERY_ATTEMPTS} veces.
	 *
	 * <p>La union exige {@code hostAuthority}: la maquina que corre el mundo manda
	 * sobre su estado, pero aplicado a una copia rancia es lo que piso en GitHub
	 * la sesion de otros el 29-ago-2026.</p>
	 */
	private static PushCheckResult pushAndCheckDetailed( Git git, UsernamePasswordCredentialsProvider credentials,
			boolean hostAuthority ) throws GitAPIException
	{
		String aside = null;
		PushCheckResult result = pushOnce( git, credentials );
		for( int attempt = 1; attempt <= PUSH_RECOVERY_ATTEMPTS && !result.success() && result.nonFastForward(); attempt++ )
		{
			// Sin autoridad de host no hay rescate: se devuelve el rechazo y el
			// llamador debe alinear con GitHub
			if( !hostAuthority )
			{
				result = new PushCheckResult( false, result.message()
						+ " Another copy updated GitHub first; align this world with GitHub before backing it up.", true, null );
				break;
			}
			try
			{
				String joined = joinWithoutTouchingTheWorld( git, credentials );
				aside = joined == null ? aside : joined;
			}
			catch( NotOursException notOurs )
			{
				app.Log.event( "GIT_BACKUP", notOurs.getMessage() );
				aside = notOurs.getMessage();
				result = new PushCheckResult( false, notOurs.getMessage(), true, null );
				break;
			}
			catch( Exception joinFailure )
			{
				app.Log.event( "GIT_BACKUP", "No se pudo unir lo que otra copia subio a GitHub", joinFailure );
				result = new PushCheckResult( false, result.message() + " " + joinFailure.getMessage(), true, null );
				break;
			}
			app.Log.event( "GIT_BACKUP", "Push rechazado por non-fast-forward; reintento " + attempt + "/" + PUSH_RECOVERY_ATTEMPTS );
			result = pushOnce( git, credentials );
		}
		return new PushCheckResult( result.success(), result.message(), result.nonFastForward(), aside );
	}

	/**
	 * Une nuestra historia con la de GitHub dejando NUESTRO mundo tal cual, en el
	 * commit y en el disco: un commit de dos padres con nuestros ficheros.
	 *
	 * <p>Hasta la 1.11 esto era un rebase, y un rebase reescribe los ficheros que
	 * el otro cambio. El 30-dic-2026 lo hizo con el servidor en marcha: sustituyo
	 * 14 regiones que tenia abiertas, el servidor siguio escribiendo en las ya
	 * borradas y todo lo jugado desde ese momento no llegaba al disco. Un mundo
	 * encendido no se toca nunca, y dos mundos tampoco se mezclan por ficheros:
	 * la copia ajena queda entera en su propia rama de GitHub.</p>
	 *
	 * @return el aviso para la persona, o {@code null} si lo ajeno no era mundo
	 */
	private static String joinWithoutTouchingTheWorld( Git git, UsernamePasswordCredentialsProvider credentials )
			throws Exception
	{
		String result = null;
		Repository repo = git.getRepository();
		git.fetch().setCredentialsProvider( credentials ).setTimeout( REMOTE_GIT_TIMEOUT_SECONDS ).call();
		ObjectId remote = repo.resolve( "refs/remotes/origin/" + repo.getBranch() );

		// Solo manda quien GitHub dice que lo tiene, y solo sobre lo que ha llegado
		// DESPUES de cogerlo. Si es de otro, si no es de nadie o si habia una partida
		// anterior que aqui falta, esta copia es la vieja: ponerla encima taparia la buena
		String myNickname = TokenStore.getSavedUserData().get( "nickname" );
		RevCommit taken = whereWeTookTheWorld( repo, remote, myNickname );
		if( taken == null || lastForeignWorldCommit( repo, taken ) != null )
		{
			String host = hostNamedIn( repo, remote );
			String mine = keepOwnCopyAside( git, credentials, myNickname );
			app.Log.event( "GIT_BACKUP", "La copia de este ordenador queda en " + mine );
			throw new NotOursException( host == null || host.equalsIgnoreCase( myNickname )
					? tr( "Someone has played since your last copy, so this one was not put on top. Yours is kept aside on GitHub." )
					: tr( "{0} has this world open now, so this copy was not put on top of theirs. It is kept aside on GitHub. Stop the world.", host ) );
		}

		RevCommit theirs = lastForeignWorldCommit( repo, remote );
		if( theirs != null )
		{
			String who = theirs.getAuthorIdent().getName();
			String branch = otherCopyBranch( who );
			keepInBranch( git, credentials, theirs.name(), branch );
			app.Log.event( "GIT_BACKUP", "La copia que " + who + " subio desde otro ordenador queda en " + branch );
			result = tr( "{0} uploaded this world from another computer. Yours has not changed; theirs is in Copy, among the earlier ones.", who );
		}

		// El fichero de hosting es lo unico que se toma de GitHub: el servidor no lo usa
		try (RevWalk walk = new RevWalk( repo );
				org.eclipse.jgit.treewalk.TreeWalk hosting = org.eclipse.jgit.treewalk.TreeWalk.forPath( repo,
						HostLock.LOCK_FILE_PATH, walk.parseCommit( remote ).getTree() ))
		{
			if( hosting != null )
				git.checkout().setStartPoint( remote.name() ).addPath( HostLock.LOCK_FILE_PATH ).call();
		}
		repo.writeMergeCommitMsg( "World backup: joined, keeping the world of the running host" );
		repo.writeMergeHeads( List.of( remote ) );
		git.commit().call();
		return result;
	}

	/**
	 * Deja una copia entera en su propia rama de GitHub. Si no entra, falla: nadie
	 * se pone encima de una copia que no esta a salvo, y se reintenta en la siguiente.
	 */
	private static void keepInBranch( Git git, UsernamePasswordCredentialsProvider credentials, String commit, String branch )
			throws GitAPIException, IOException
	{
		Iterable<PushResult> results = git.push().setCredentialsProvider( credentials ).setTimeout( REMOTE_GIT_TIMEOUT_SECONDS )
				.setRefSpecs( new org.eclipse.jgit.transport.RefSpec( commit + ":refs/heads/" + branch ) ).call();
		boolean kept = false;
		for( PushResult pushed : results )
		{
			for( RemoteRefUpdate update : pushed.getRemoteUpdates() )
			{
				kept = update.getStatus() == RemoteRefUpdate.Status.OK || update.getStatus() == RemoteRefUpdate.Status.UP_TO_DATE;
				if( !kept )
					throw new IOException( tr( "GitHub did not accept the copy: {0}", update.getStatus() ) );
			}
		}
		if( !kept )
			throw new IOException( tr( "Git did not report a remote branch update." ) );
	}

	/** Nuestra copia no puede ir encima de lo que hay en GitHub: ya esta guardada aparte y se le dice a la persona. */
	private static final class NotOursException extends IOException
	{
		NotOursException( String message )
		{
			super( message );
		}
	}

	/**
	 * El commit con el que cogimos el mundo: el mas antiguo de la racha en la que
	 * GitHub lo tiene a nuestro nombre. {@code null} si ahora no es nuestro.
	 */
	private static RevCommit whereWeTookTheWorld( Repository repo, ObjectId remote, String myNickname ) throws IOException
	{
		RevCommit result = null;
		try (RevWalk walk = new RevWalk( repo ))
		{
			RevCommit commit = walk.parseCommit( remote );
			while( commit != null && myNickname.equalsIgnoreCase( hostNamedIn( repo, commit ) ) )
			{
				result = commit;
				commit = commit.getParentCount() == 0 ? null : walk.parseCommit( commit.getParent( 0 ) );
			}
		}
		return result;
	}

	// Una rama por sesion de la aplicacion: la partida sigue creciendo en ella
	private static String ownCopyBranch;

	private static String keepOwnCopyAside( Git git, UsernamePasswordCredentialsProvider credentials, String myNickname )
			throws GitAPIException, IOException
	{
		if( ownCopyBranch == null )
			ownCopyBranch = otherCopyBranch( myNickname );
		try
		{
			keepInBranch( git, credentials, "HEAD", ownCopyBranch );
		}
		catch( IOException anotherHistory )
		{
			// Entre medias se bajo el mundo de GitHub: esta es otra partida y va en otra rama
			ownCopyBranch = otherCopyBranch( myNickname );
			keepInBranch( git, credentials, "HEAD", ownCopyBranch );
		}
		return ownCopyBranch;
	}

	private static String otherCopyBranch( String who )
	{
		return OTHER_COPY_PREFIX + who.replaceAll( "[^A-Za-z0-9]+", "-" ) + "-" + java.time.LocalDateTime.now()
				.format( java.time.format.DateTimeFormatter.ofPattern( "yyyyMMdd-HHmmss-SSS" ) );
	}

	/** Quien tiene abierto el mundo segun el fichero de hosting de ese commit, o {@code null}. */
	private static String hostNamedIn( Repository repo, ObjectId commit ) throws IOException
	{
		String result = null;
		try (RevWalk walk = new RevWalk( repo );
				org.eclipse.jgit.treewalk.TreeWalk hosting = org.eclipse.jgit.treewalk.TreeWalk.forPath( repo,
						HostLock.LOCK_FILE_PATH, walk.parseCommit( commit ).getTree() ))
		{
			if( hosting != null )
				result = JSON_MAPPER.readTree( repo.open( hosting.getObjectId( 0 ) ).getBytes() ).path( "host" ).asText( null );
		}
		catch( com.fasterxml.jackson.core.JsonProcessingException unreadable )
		{
			// Un fichero que no se entiende no nombra a nadie
		}
		return result;
	}

	/** El ultimo commit de GitHub que no tenemos y que cambia algo mas que el fichero de hosting. */
	private static RevCommit lastForeignWorldCommit( Repository repo, ObjectId remote ) throws IOException
	{
		RevCommit result = null;
		try (RevWalk walk = new RevWalk( repo ))
		{
			walk.markStart( walk.parseCommit( remote ) );
			walk.markUninteresting( walk.parseCommit( repo.resolve( "HEAD" ) ) );
			for( RevCommit commit : walk )
			{
				if( commit.getParentCount() == 0 || !onlyHostingFileChanged( repo, commit.getParent( 0 ), commit ) )
				{
					result = commit;
					break;
				}
			}
		}
		return result;
	}

	/**
	 * Un push cuenta como bueno solo si GitHub reporta OK o UP_TO_DATE en cada
	 * referencia. Salidas múltiples a propósito: hay dos bucles anidados sobre las
	 * referencias remotas y el primer rechazo debe abandonarlos los dos.
	 */
	private static PushCheckResult pushOnce( Git git, UsernamePasswordCredentialsProvider credentials ) throws GitAPIException
	{
		Iterable<PushResult> pushResults = git.push()
				.setCredentialsProvider( credentials )
				.setTimeout( REMOTE_GIT_TIMEOUT_SECONDS )
				.setProgressMonitor( app.TransferProgress.monitorFor( tr( "Backing up world" ) ) )
				.call();
		boolean updateFound = false;
		for( PushResult pushResult : pushResults )
		{
			for( RemoteRefUpdate update : pushResult.getRemoteUpdates() )
			{
				updateFound = true;
				RemoteRefUpdate.Status status = update.getStatus();
				if( status != RemoteRefUpdate.Status.OK && status != RemoteRefUpdate.Status.UP_TO_DATE )
				{
					app.Log.event( "GIT_BACKUP",
							"Git push rejected for " + update.getRemoteName() + ": " + status + " " + update.getMessage() );
					String detail = update.getMessage() == null ? "" : " (" + update.getMessage() + ")";
					return new PushCheckResult( false, tr( "GitHub did not accept the copy: {0}", status + detail ),
							status == RemoteRefUpdate.Status.REJECTED_NONFASTFORWARD, null );
				}
			}
		}
		// Sin ninguna referencia actualizada no hay confirmacion que valga: se trata
		// como fallo para no dar por salvado un mundo que nadie recibio
		return new PushCheckResult( updateFound,
				updateFound ? tr( "GitHub accepted the push." ) : tr( "Git did not report a remote branch update." ), false, null );
	}

	/** Un push suelto, sin rescate si GitHub ha avanzado: quien llama tiene el mundo a su nombre y deshace lo suyo. */
	static BackupPushResult pushConfirmed( Git git, UsernamePasswordCredentialsProvider credentials ) throws GitAPIException
	{
		PushCheckResult pushed = pushOnce( git, credentials );
		return new BackupPushResult( pushed.success(), pushed.success() ? 1 : 0, pushed.message() );
	}

	/** Todo lo que Git ve distinto, menos lo que el preflight considera de runtime. */
	private static Set<String> backupPaths( Status status )
	{
		Set<String> paths = new LinkedHashSet<>();
		paths.addAll( status.getAdded() );
		paths.addAll( status.getChanged() );
		paths.addAll( status.getModified() );
		paths.addAll( status.getMissing() );
		paths.addAll( status.getRemoved() );
		paths.addAll( status.getUntracked() );
		paths.addAll( status.getConflicting() );
		paths.removeIf( path -> GitBackupPreflight.isRuntimeOnly( Path.of( path ) ) );
		return paths;
	}

	private static boolean hasStagedChanges( Status status )
	{
		return !status.getAdded().isEmpty() || !status.getChanged().isEmpty() || !status.getRemoved().isEmpty();
	}

	private static String portablePath( Path path )
	{
		return path.toString().replace( '\\', '/' );
	}

	// ---- FASE 6 — Autosave en caliente -------------------------------------

	public static void setAutoSaveInterval( int seconds )
	{
		autoSaveSecondsInterval = seconds;
		saveAutoSaveInterval();
		if( serverAutoSaveIsActive )
		{
			// Parar y ESPERAR al hilo anterior: si no, el viejo sigue vivo y se
			// duplican los ciclos de save-off/push por cada cambio de intervalo
			stopAutoSaveAndWait();
			activeAutoSave();
		}
	}

	public static void saveAutoSaveInterval()
	{
		saveAutoSaveInterval( autoSaveSecondsInterval );
	}

	public static void saveAutoSaveInterval( int seconds )
	{
		// Por debajo de 2 minutos el ciclo save-off/push se solapa consigo mismo
		if( seconds != 0 && seconds < 2 * 60 )
			throw new RuntimeException( "Autosave interval can not be lower than 2 minutes" );

		do
		{
			Path networkNamePath = app.AppPaths.dataFile( "networkName.properties" );
			if( !(Files.exists( networkNamePath )) )
				break;

			// Leer entero ANTES de abrir para escribir: abrir el fichero de salida lo
			// vacia, y con el se iba el nombre de la red que vive en el mismo sitio
			Properties props = new Properties();
			try (FileInputStream in = new FileInputStream( networkNamePath.toFile() ))
			{
				props.load( in );
			}
			catch( IOException readFailure )
			{
				app.Log.event( "GIT_BACKUP", "No se pudo leer " + networkNamePath + " antes de guardar el autosave", readFailure );
				Dialogs.error( tr( "A file could not be read or written: {0}", networkNamePath ) );
				break;
			}

			String wanted = Integer.toString( seconds );
			if( !wanted.equals( props.getProperty( "autoSaveInterval" ) ) )
			{
				props.setProperty( "autoSaveInterval", wanted );
				try (FileOutputStream out = new FileOutputStream( networkNamePath.toFile() ))
				{
					props.store( out, "Updated seconds interval" );
				}
				catch( IOException writeFailure )
				{
					app.Log.event( "GIT_BACKUP", "No se pudo guardar el intervalo de autosave en " + networkNamePath, writeFailure );
					Dialogs.error( tr( "A file could not be read or written: {0}", networkNamePath ) );
				}
			}

			if( autoSaveSecondsInterval != seconds )
				autoSaveSecondsInterval = seconds;
		} while( false );
	}

	/** Fecha de lo ultimo que GitHub tiene de este mundo, o null si no se sabe. Lee la rama remota ya conocida: sin red. */
	public static java.time.Instant lastConfirmedCopy( Path repoPath )
	{
		java.time.Instant result = null;
		try (Git git = Git.open( repoPath.toFile() );
				org.eclipse.jgit.revwalk.RevWalk history = new org.eclipse.jgit.revwalk.RevWalk( git.getRepository() ))
		{
			var confirmed = git.getRepository().exactRef( "refs/remotes/origin/" + git.getRepository().getBranch() );
			if( confirmed != null )
			{
				// Abrir un mundo tambien es un commit, y no es una copia: se salta
				history.markStart( history.parseCommit( confirmed.getObjectId() ) );
				history.setTreeFilter( worldChanges() );
				RevCommit lastWorld = history.next();
				result = lastWorld == null ? null : java.time.Instant.ofEpochSecond( lastWorld.getCommitTime() );
			}
		}
		catch( IOException unreadable )
		{
			// Sin repositorio legible no hay fecha que dar, y la interfaz pone «—»
		}
		return result;
	}

	public static int getSavedAutoSaveInteval()
	{
		int result;
		do
		{
			Path networkNamePath = app.AppPaths.dataFile( "networkName.properties" );
			if( !(Files.exists( networkNamePath )) )
			{
				result = autoSaveSecondsInterval;
				break;
			}

			Properties props = new Properties();
			try (FileInputStream in = new FileInputStream( networkNamePath.toFile() ))
			{
				props.load( in );
				if( props.containsKey( "autoSaveInterval" ) )
					autoSaveSecondsInterval = Integer.parseInt( props.getProperty( "autoSaveInterval" ) );
				result = autoSaveSecondsInterval;
				break;
			}
			catch( IOException readFailure )
			{
				app.Log.event( "GIT_BACKUP", "No se pudo leer el intervalo de autosave de " + networkNamePath, readFailure );
				Dialogs.error( tr( "A file could not be read or written: {0}", networkNamePath ) );
			}

			// Fallo de lectura: se sigue con el intervalo que ya tuviera en memoria
			result = autoSaveSecondsInterval;
		} while( false );
		return result;
	}

	/** Serializes live saves against the stop backup so both never commit at once. */
	private static final Object LIVE_SAVE_MUTEX = new Object();
	static long saveConfirmationTimeoutSeconds = 60;

	public static void activeAutoSave()
	{
		if( serverAutoSaveIsActive )
			return;
		if( autoSaveSecondsInterval <= 0 )
			return;

		if( MainFrame.serverIsOn && MainFrame.serverProcess != null && MainFrame.serverWriter != null )
		{
			autoSaveProcess = new Thread( () ->
			{
				serverAutoSaveIsActive = true;
				try
				{
					keepCopying();
				}
				finally
				{
					serverAutoSaveIsActive = false;
					app.WorldHealth.current().nextCopyAt( null );
				}
			}, "endershare-live-autosave" );
			autoSaveProcess.setDaemon( true );
			autoSaveProcess.start();
		}
	}

	/** Un fallo pasajero no espera al turno siguiente: con diez minutos por turno, dos fallos eran media hora sin copia. */
	private static final long[] RETRY_SECONDS = { 60, 120, 300 };
	private static final Object COPY_SIGNAL   = new Object();
	private static boolean copyAsked;

	private static void keepCopying()
	{
		int failures = 0;
		// El arranque acaba de pushear el mundo al día: el primer guardado espera un intervalo entero
		while( serverAutoSaveIsActive && isServerAlive() )
		{
			long seconds = failures == 0 ? autoSaveSecondsInterval
					: Math.min( autoSaveSecondsInterval, RETRY_SECONDS[Math.min( failures, RETRY_SECONDS.length ) - 1] );
			app.WorldHealth.current().nextCopyAt( java.time.Instant.now().plusSeconds( seconds ) );
			if( !waitForNextCopy( seconds ) || !serverAutoSaveIsActive || !isServerAlive() )
				break;
			failures = copyWhilePlaying() ? 0 : failures + 1;
		}
	}

	/**
	 * Una copia que NUNCA lanza. Sin esto, un error que no fuera Exception mataba el
	 * hilo de las copias: el mundo seguía abierto, la pantalla en «Al día» y no se
	 * volvía a copiar nada hasta pararlo.
	 */
	private static boolean copyWhilePlaying()
	{
		boolean result = false;
		try
		{
			result = performLiveSave();
		}
		catch( Throwable unexpected )
		{
			app.Log.event( "GIT_BACKUP", "La copia en marcha fallo por donde nadie la esperaba", unexpected );
			app.WorldHealth.current().copyFailed( app.Failure.of( unexpected ) );
		}
		return result;
	}

	private static boolean isServerAlive()
	{
		return MainFrame.serverProcess != null && MainFrame.serverProcess.isAlive();
	}

	/** @return false si le han pedido que pare: la copia de parada se encarga del resto */
	private static boolean waitForNextCopy( long seconds )
	{
		boolean result = true;
		long deadline  = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos( seconds );
		synchronized( COPY_SIGNAL )
		{
			try
			{
				for( long left = deadline - System.nanoTime(); left > 0 && !copyAsked; left = deadline - System.nanoTime() )
					COPY_SIGNAL.wait( Math.max( 1, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis( left ) ) );
			}
			catch( InterruptedException interrupted )
			{
				Thread.currentThread().interrupt();
				result = false;
			}
			copyAsked = false;
		}
		return result;
	}

	/** «Copiar ahora»: adelanta la siguiente, o hace una suelta si las automáticas están apagadas. */
	public static void copyNow()
	{
		if( serverAutoSaveIsActive )
		{
			synchronized( COPY_SIGNAL )
			{
				copyAsked = true;
				COPY_SIGNAL.notifyAll();
			}
		}
		else if( isServerAlive() )
		{
			Thread once = new Thread( GitUtils::copyWhilePlaying, "endershare-copy-now" );
			once.setDaemon( true );
			// La parada espera por este hilo igual que por el de las automaticas
			autoSaveProcess = once;
			once.start();
		}
	}

	/**
	 * Una foto en caliente: congelar escrituras, volcar a disco, esperar el "Saved
	 * the game" del propio servidor, commitear el árbol entero y reactivar SIEMPRE
	 * el guardado. Un push fallido reintenta en el siguiente ciclo en vez de matar
	 * el bucle: un corte transitorio de red o del antivirus no debe dejar el mundo
	 * sin protección en caliente.
	 */
	static boolean performLiveSave()
	{
		synchronized( LIVE_SAVE_MUTEX )
		{
			app.WorldHealth health = app.WorldHealth.current();
			List<Path> replaced    = app.WorldFileGuard.replaced();
			if( !replaced.isEmpty() )
			{
				// Lo del disco ya no es lo que se está jugando: copiarlo subiría una mezcla
				// de dos partidas encima de la última copia buena
				app.Log.event( "WORLD_GUARD", "Ficheros cambiados con el mundo abierto: " + replaced );
				int count = replaced.size();
				health.raise( app.WorldHealth.Kind.CHANGED_BELOW, app.WorldHealth.Severity.SERIOUS, app.WorldHealth.Remedy.STOP_WORLD,
						() -> count == 1 ? tr( "Another program has changed a world file. What you play in that place is not saved: the world has to be stopped and started again." )
						: tr( "Another program has changed {0} world files. What you play in those places is not saved: the world has to be stopped and started again.", count ) );
				return false;
			}
			warnAboutLittleSpace();

			BackupPushResult copy = new BackupPushResult( false, 0, "", app.Failure.MINECRAFT_SILENT );
			try
			{
				ForgeUtils.sendCommand( "/save-off", MainFrame.serverProcess, MainFrame.serverWriter );
				boolean flushed = ForgeUtils.flushWorldToDisk( MainFrame.serverProcess, MainFrame.serverWriter,
						saveConfirmationTimeoutSeconds );
				if( flushed )
				{
					ForgeUtils.sendCommand( "/say Saving world, creating backup...", MainFrame.serverProcess, MainFrame.serverWriter );
					// Con el server de esta maquina corriendo: es EL host activo
					copy = commitAndPush( MainFrame.serverOpenedDirectory.toPath(), false, true );
				}
			}
			finally
			{
				// Pase lo que pase, el server recupera su guardado normal
				ForgeUtils.sendCommand( "/save-on", MainFrame.serverProcess, MainFrame.serverWriter );
			}
			// Pulsar «parar» corta la espera: no es un fallo, y la copia de parada viene detras
			if( Thread.currentThread().isInterrupted() )
				return false;
			// Si el mundo ya es de otro, eso es lo que hay que leer, y no «la copia ha fallado»
			if( !copy.success() && !health.has( app.WorldHealth.Kind.NOT_THE_HOST ) )
				health.copyFailed( copy.failure() == null ? app.Failure.UNKNOWN : copy.failure(),
						copy.failure() == app.Failure.DOES_NOT_FIT ? copy.message() : null );
			if( MainFrame.window != null )
			{
				MainFrame.window.appendDashboardActivity( copy.success()
						? tr( "World copied to GitHub while you play" )
						: tr( "The copy while playing failed: {0}", (copy.failure() == null ? app.Failure.UNKNOWN : copy.failure()).what() ) );
			}
			return copy.success();
		}
	}

	/**
	 * Con el mundo ya parado, devuelve lo que otro programa cambió por debajo y lo
	 * cuenta. Si no se puede, el mundo se queda sin copiar y con su aviso: la
	 * siguiente copia lo intenta otra vez antes de subir nada.
	 *
	 * @return por qué no se ha podido, o {@code null} si está hecho
	 */
	public static app.Failure settleChangedFiles( Path server )
	{
		app.Failure result = null;
		app.WorldHealth health = app.WorldHealth.current();
		List<Path> changed = List.of();
		try
		{
			changed     = app.WorldFileGuard.toPutBack( server );
			int putBack = putBackChangedFiles( server, changed );
			app.WorldFileGuard.nothingPending( server );
			app.WorldFileGuard.forget();
			health.settle( app.WorldHealth.Kind.CHANGED_BELOW );
			if( putBack > 0 )
				health.raise( app.WorldHealth.Kind.OTHER_COPY, app.WorldHealth.Severity.NOTICE, app.WorldHealth.Remedy.UNDERSTOOD,
						() -> putBack == 1 ? tr( "The world file that another program had changed is back as in the last copy." )
								: tr( "The {0} world files that another program had changed are back as in the last copy.", putBack ) );
		}
		catch( Exception failed )
		{
			app.Log.event( "WORLD_GUARD", "No se pudieron devolver los ficheros cambiados de " + server, failed );
			app.Failure why = app.Failure.of( failed );
			try
			{
				if( !changed.isEmpty() )
					app.WorldFileGuard.leavePending( server, changed );
			}
			catch( IOException notWritten )
			{
				app.Log.event( "WORLD_GUARD", "No se pudo apuntar lo que falta por devolver en " + server, notWritten );
			}
			health.raise( app.WorldHealth.Kind.CHANGED_BELOW, app.WorldHealth.Severity.SERIOUS, app.WorldHealth.Remedy.RETRY_COPY, () -> notPutBack( why ) );
			result = why;
		}
		return result;
	}

	private static String notPutBack( app.Failure why )
	{
		return tr( "Another program changed files of this world and they could not be put back: {0}. It is not copied to GitHub until then.", why.what() );
	}

	/**
	 * Con el mundo ya parado: los ficheros que otro programa cambió por debajo
	 * vuelven a como estaban en la última copia. Lo que escribió el servidor en
	 * ellos se fue con los borrados, y subir los de fuera taparía la última buena.
	 * Los de fuera se guardan aparte, por si los puso alguien a propósito.
	 *
	 * @return cuántos han vuelto
	 * @throws Exception si alguno no ha podido volver
	 */
	private static int putBackChangedFiles( Path server, List<Path> replaced ) throws Exception
	{
		int result = 0;
		// Sin repositorio no hay copia a la que volver ni nada que tapar en GitHub
		if( replaced.isEmpty() || !Files.isDirectory( server.resolve( ".git" ) ) )
			return 0;
		try (Git git = Git.open( server.toFile() ))
		{
			Path aside = app.AppPaths.dataFile( "changed-files" ).resolve( Long.toString( System.currentTimeMillis() ) );
			Set<String> copied = trackedPaths( git );
			List<String> wanted = new ArrayList<>();
			for( Path file : replaced )
			{
				String path = portablePath( server.relativize( file ) );
				if( !copied.contains( path ) )
					continue;
				if( Files.exists( file ) )
				{
					Files.createDirectories( aside.resolve( path ).getParent() );
					Files.copy( file, aside.resolve( path ), java.nio.file.StandardCopyOption.REPLACE_EXISTING );
				}
				wanted.add( path );
			}
			if( !wanted.isEmpty() )
				git.checkout().setStartPoint( "HEAD" ).addPaths( wanted ).call();
			result = wanted.size();
			app.Log.event( "WORLD_GUARD", "Vuelven a la ultima copia " + wanted + "; los que habia, en " + aside );
		}
		return result;
	}

	private static Set<String> trackedPaths( Git git ) throws IOException
	{
		Set<String> result = new java.util.HashSet<>();
		org.eclipse.jgit.dircache.DirCache index = git.getRepository().readDirCache();
		for( int entry = 0; entry < index.getEntryCount(); entry++ )
			result.add( index.getEntry( entry ).getPathString() );
		return result;
	}

	/** Un disco lleno corta la copia a medias y también lo que escribe Minecraft: se dice antes. */
	private static final long LITTLE_SPACE_BYTES = 2L * 1024 * 1024 * 1024;

	private static void warnAboutLittleSpace()
	{
		app.WorldHealth health = app.WorldHealth.current();
		try
		{
			long free = Files.getFileStore( MainFrame.serverOpenedDirectory.toPath() ).getUsableSpace();
			if( free < LITTLE_SPACE_BYTES )
				health.raise( app.WorldHealth.Kind.LITTLE_SPACE, app.WorldHealth.Severity.WARNING, app.WorldHealth.Remedy.UNDERSTOOD,
						() -> tr( "This computer has {0} left. Free some space: without it the world cannot be saved.", GitBackupPreflight.humanSize( free ) ) );
			else
				health.settle( app.WorldHealth.Kind.LITTLE_SPACE );
		}
		catch( IOException unmeasurable )
		{
			// Si no se puede medir, el fallo de verdad se vera al copiar
		}
	}

	/**
	 * Para el bucle de autosave y espera (con límite) a la foto en curso antes de
	 * que corra el backup de parada. El join se acota por encima del timeout de red
	 * para que una red colgada no congele el botón STOP para siempre.
	 */
	public static void stopAutoSaveAndWait()
	{
		serverAutoSaveIsActive = false;
		Thread process = autoSaveProcess;
		if( process != null )
		{
			process.interrupt();
			try
			{
				process.join( (REMOTE_GIT_TIMEOUT_SECONDS + 120) * 1000L );
			}
			catch( InterruptedException interrupted )
			{
				Thread.currentThread().interrupt();
			}
		}
		autoSaveProcess = null;
	}

	// ---- FASE 7 — Sincronizacion con el remoto -----------------------------

	/**
	 * En qué situación está la copia local respecto a GitHub.
	 *
	 * <p>{@link #DIVERGED} y {@link #UNREACHABLE} son estados DISTINTOS a
	 * propósito: {@link #isRemoteRepoHeadFordward} los devolvía a los dos como
	 * {@code null} y quien llamaba no podía distinguir "hay que rescatar este
	 * mundo" de "vuelve a intentarlo cuando tengas red".</p>
	 */
	public enum SyncState
	{
		/** Local y remoto en el mismo commit. */
		UP_TO_DATE,
		/** El remoto va por delante: se puede traer con un fast-forward. */
		BEHIND,
		/** El local va por delante: el respaldo empujará limpio. */
		AHEAD,
		/** Historias incompatibles. Con un mundo binario esto NO se puede fusionar. */
		DIVERGED,
		/** Sin red, sin sesión o sin remoto: no se sabe, y no se toca nada. */
		UNREACHABLE
	}

	/** Un cerrojo de Git mas viejo que esto es de un proceso que murio con el puesto. */
	private static final long ABANDONED_LOCK_MINUTES = 15;
	private static final List<String> REBASE_FOLDERS = List.of( "rebase-merge", "rebase-apply" );

	private static void removeAbandonedLocks( Repository repo ) throws IOException
	{
		java.time.Instant limit = java.time.Instant.now().minus( Duration.ofMinutes( ABANDONED_LOCK_MINUTES ) );
		for( String name : List.of( "index.lock", "HEAD.lock" ) )
		{
			Path lock = repo.getDirectory().toPath().resolve( name );
			if( Files.exists( lock ) && Files.getLastModifiedTime( lock ).toInstant().isBefore( limit ) )
			{
				Files.deleteIfExists( lock );
				app.Log.event( "GIT_BACKUP", "Retirado un cerrojo abandonado: " + lock );
			}
		}
	}

	private static boolean hasInterruptedRebase( Path repoDirectory )
	{
		boolean result = false;
		try (Git git = Git.open( repoDirectory.toFile() ))
		{
			result = isRebaseInterrupted( git.getRepository() );
		}
		catch( IOException notARepository )
		{
			// Sin repositorio no hay nada a medias; quien llama dira lo que falte
		}
		return result;
	}

	private static boolean isRebaseInterrupted( Repository repo )
	{
		Path gitDirectory = repo.getDirectory().toPath();
		return REBASE_FOLDERS.stream().anyMatch( folder -> Files.exists( gitDirectory.resolve( folder ).resolve( "head-name" ) ) );
	}

	/**
	 * Saca la carpeta de un rebase a medias, que es como la dejan las versiones
	 * hasta la 1.11 si se cierran mientras guardan: HEAD suelto, la rama sin
	 * mover y ningun boton de la aplicacion capaz de seguir.
	 *
	 * <p>Los ficheros del mundo no se tocan. HEAD vuelve a su rama, que conserva
	 * los commits de esta maquina, y lo que haya en el disco queda como cambios
	 * sin copiar. Esos ficheros son una mezcla de dos partidas: solo se llama
	 * desde el rescate, que lo aparta todo en una rama, nunca desde una copia.</p>
	 */
	private static void leaveInterruptedRebase( Git git ) throws IOException, GitAPIException
	{
		Repository repo = git.getRepository();
		for( String folder : REBASE_FOLDERS )
		{
			Path halfway = repo.getDirectory().toPath().resolve( folder );
			Path headName = halfway.resolve( "head-name" );
			if( !Files.exists( headName ) )
				continue;
			String branch = Files.readString( headName ).trim();
			if( branch.startsWith( "refs/heads/" ) )
			{
				repo.updateRef( "HEAD", false ).link( branch );
				// La carpeta del rebase es la unica que sabe cual era la rama: no se borra
				// hasta ver a HEAD de vuelta en ella
				if( !branch.equals( repo.getFullBranch() ) )
					throw new IOException( "HEAD did not go back to " + branch );
			}
			org.eclipse.jgit.util.FileUtils.delete( halfway.toFile(), org.eclipse.jgit.util.FileUtils.RECURSIVE );
			git.reset().setMode( org.eclipse.jgit.api.ResetCommand.ResetType.MIXED ).call();
			app.Log.event( "GIT_BACKUP", "Un rebase a medias en " + repo.getDirectory() + " se ha dejado en " + branch );
		}
	}

	/**
	 * Clasifica la copia local contra {@code origin/<rama>}, haciendo fetch antes.
	 *
	 * <p>Es la puerta que faltaba. El arranque empujaba antes de mirar esto, así
	 * que una copia desfasada creaba un commit propio ANTES de enterarse de que
	 * iba por detrás: ese commit es lo que convierte un simple desfase en una
	 * divergencia irreversible, porque un mundo de Minecraft son ficheros
	 * binarios y no existe fusión posible.</p>
	 */
	public static SyncState syncState( Path repoPath )
	{
		SyncState result = SyncState.UNREACHABLE;
		do
		{
			Map<String, String> userdata;
			try
			{
				userdata = TokenStore.getSavedUserData();
			}
			catch( Exception invalidSession )
			{
				break;
			}
			if( !hasRemoteOrigin( repoPath ) )
				break;

			UsernamePasswordCredentialsProvider credentials = new UsernamePasswordCredentialsProvider( userdata.get( "nickname" ),
					userdata.get( "token" ) );

			try (Git git = Git.open( repoPath.toFile() ))
			{
				WorldCopies.finishInterrupted( git );
				removeAbandonedLocks( git.getRepository() );
				// Con HEAD suelto no hay rama que comparar. Se dice lo que es: una copia
				// que hay que apartar antes de seguir
				if( isRebaseInterrupted( git.getRepository() ) )
				{
					result = SyncState.DIVERGED;
					break;
				}
				git.fetch().setCredentialsProvider( credentials ).setTimeout( REMOTE_GIT_TIMEOUT_SECONDS ).call();

				Repository repo = git.getRepository();
				String branch = repo.getBranch();
				ObjectId local = repo.resolve( "HEAD" );
				ObjectId remote = repo.resolve( "refs/remotes/origin/" + branch );
				// Un remoto vacio todavia no es un desfase: el primer respaldo lo llena
				if( remote == null )
				{
					result = local == null ? SyncState.UP_TO_DATE : SyncState.AHEAD;
					break;
				}
				if( local == null )
				{
					result = SyncState.BEHIND;
					break;
				}

				// Abrir, liberar o «quiero jugar» son commits de GitHub en esta misma rama,
				// pero no son mundo: se incorporan aqui. Tomarlos por «un mundo mas nuevo»
				// apartaba la ultima partida y arrancaba sobre la copia vieja
				if( absorbHostingCommits( git, local, remote ) )
					local = repo.resolve( "HEAD" );

				try (RevWalk walk = new RevWalk( repo ))
				{
					RevCommit localCommit = walk.parseCommit( local );
					RevCommit remoteCommit = walk.parseCommit( remote );
					boolean localIsAncestor = walk.isMergedInto( localCommit, remoteCommit );
					boolean remoteIsAncestor = walk.isMergedInto( remoteCommit, localCommit );

					if( localIsAncestor && remoteIsAncestor )
						result = SyncState.UP_TO_DATE;
					else if( localIsAncestor )
						result = SyncState.BEHIND;
					else if( remoteIsAncestor )
						result = SyncState.AHEAD;
					else
						result = SyncState.DIVERGED;
				}
			}
			catch( Exception compareFailure )
			{
				// UNREACHABLE, no DIVERGED: sin poder comparar no se rescata nada.
				// Confundirlos haria que una caida de red disparase un reset del mundo
				app.Log.event( "GIT_BACKUP", "No se pudo clasificar la sincronia de " + repoPath, compareFailure );
			}
		} while( false );
		return result;
	}

	/**
	 * Incorpora lo que GitHub tiene de mas cuando es SOLO el fichero de hosting. El
	 * mundo del disco, tenga o no cambios sin copiar, no se toca.
	 *
	 * @return true si HEAD se ha movido
	 */
	private static boolean absorbHostingCommits( Git git, ObjectId local, ObjectId remote ) throws IOException, GitAPIException
	{
		Repository repo = git.getRepository();
		ObjectId base;
		try (RevWalk walk = new RevWalk( repo ))
		{
			walk.setRevFilter( org.eclipse.jgit.revwalk.filter.RevFilter.MERGE_BASE );
			walk.markStart( walk.parseCommit( local ) );
			walk.markStart( walk.parseCommit( remote ) );
			RevCommit common = walk.next();
			base = common == null ? null : common.getId();
		}
		if( base == null || base.equals( remote ) || !onlyHostingFileChanged( repo, base, remote ) )
			return false;

		boolean localHasCommits = !base.equals( local );
		if( !localHasCommits )
			git.reset().setMode( org.eclipse.jgit.api.ResetCommand.ResetType.SOFT ).setRef( remote.name() ).call();
		git.checkout().setStartPoint( remote.name() ).addPath( HostLock.LOCK_FILE_PATH ).call();
		if( localHasCommits )
		{
			// Copias que no llegaron a GitHub: se unen con un commit de dos padres, sin
			// reescribirlas, y el siguiente push las sube
			repo.writeMergeCommitMsg( "World backup: joined with the hosting file" );
			repo.writeMergeHeads( List.of( remote ) );
			git.commit().call();
		}
		return true;
	}

	private static boolean onlyHostingFileChanged( Repository repo, ObjectId from, ObjectId to ) throws IOException
	{
		try (RevWalk walk = new RevWalk( repo );
				org.eclipse.jgit.treewalk.TreeWalk changes = new org.eclipse.jgit.treewalk.TreeWalk( repo ))
		{
			changes.addTree( walk.parseCommit( from ).getTree() );
			changes.addTree( walk.parseCommit( to ).getTree() );
			changes.setRecursive( true );
			changes.setFilter( worldChanges() );
			return !changes.next();
		}
	}

	/** Diferencias que son mundo: todas menos el fichero de hosting. */
	private static org.eclipse.jgit.treewalk.filter.TreeFilter worldChanges()
	{
		return org.eclipse.jgit.treewalk.filter.AndTreeFilter.create( org.eclipse.jgit.treewalk.filter.TreeFilter.ANY_DIFF,
				org.eclipse.jgit.treewalk.filter.PathFilter.create( HostLock.LOCK_FILE_PATH ).negate() );
	}

	/**
	 * Resultado de alinear una copia con GitHub.
	 *
	 * @param ready           si se puede seguir (respaldar, arrancar)
	 * @param state           en qué situación estaba la copia antes de alinear
	 * @param snapshotBranch  rama donde quedó lo local, o cadena vacía si no hizo falta
	 * @param message         explicación para la persona que está delante
	 */
	public record AlignmentResult( boolean ready, SyncState state, String snapshotBranch, String message )
	{
		static AlignmentResult ready( SyncState state, String message )
		{
			return new AlignmentResult( true, state, "", message );
		}

		static AlignmentResult recovered( SyncState state, String snapshotBranch )
		{
			String message = snapshotBranch.isEmpty()
					? tr( "The confirmed world was restored from GitHub." )
					: tr( "The latest copy was downloaded. Your changes are kept in {0}.", snapshotBranch );
			return new AlignmentResult( true, state, snapshotBranch, message );
		}

		static AlignmentResult blocked( SyncState state, String message )
		{
			return new AlignmentResult( false, state, "", message );
		}
	}

	/**
	 * Deja la copia local alineada con GitHub ANTES de respaldar o arrancar nada.
	 *
	 * <p>Es la puerta que faltaba. Cuando el respaldo iba primero, una copia
	 * desfasada commiteaba su disco antes de saber que iba por detrás y ese
	 * commit separaba las historias para siempre.</p>
	 *
	 * <p>Estar por detrás CON cambios sin respaldar se trata igual que una
	 * divergencia: esos cambios se hicieron sobre un mundo viejo, así que
	 * conservarlos y subirlos después es exactamente lo que rompe el servidor.
	 * Se guardan en una rama y se trae el mundo confirmado; no se pierde nada y
	 * no hay ninguna decisión que trasladar a quien sólo quiere jugar.</p>
	 */
	public static AlignmentResult alignWithRemote( Path repoPath )
	{
		try (Git git = Git.open( repoPath.toFile() ))
		{
			WorldCopies.finishInterrupted( git );
		}
		catch( org.eclipse.jgit.errors.RepositoryNotFoundException firstTime )
		{
			// Todavia no hay repositorio: no hay nada a medias
		}
		catch( Exception halfway )
		{
			// Ni se compara ni se arranca: en el disco hay medio mundo de cada
			app.Log.event( "GIT_BACKUP", "No se pudo deshacer una vuelta a mitad en " + repoPath, halfway );
			return AlignmentResult.blocked( SyncState.DIVERGED, WorldCopies.halfway( halfway ) );
		}
		if( app.WorldFileGuard.isPending( repoPath ) )
		{
			app.Failure stillThere = settleChangedFiles( repoPath );
			if( stillThere != null )
				return AlignmentResult.blocked( SyncState.DIVERGED, notPutBack( stillThere ) );
		}
		SyncState state = syncState( repoPath );
		AlignmentResult result;
		do
		{
			if( state == SyncState.UP_TO_DATE || state == SyncState.AHEAD )
			{
				result = AlignmentResult.ready( state, tr( "This world matches GitHub." ) );
				break;
			}
			if( state == SyncState.UNREACHABLE )
			{
				// Nunca se rescata a ciegas: sin poder comparar, un reset destruiria
				// el mundo de quien juega por una simple caida de conexion
				result = AlignmentResult.blocked( state,
						tr( "GitHub could not be reached, so this world could not be checked." ) );
				break;
			}
			if( state == SyncState.BEHIND && !hasLocalChanges( repoPath ) )
			{
				result = pull( repoPath )
						? AlignmentResult.ready( state, tr( "This world was behind GitHub and has been brought up to date." ) )
						: AlignmentResult.blocked( state, tr( "The latest world could not be downloaded from GitHub." ) );
				break;
			}

			String snapshotBranch = snapshotLocalChangesAndTakeRemote( repoPath );
			if( snapshotBranch == null )
			{
				result = AlignmentResult.blocked( state,
						tr( "This world could not be recovered automatically. Nothing was deleted; your copy is still here." ) );
				break;
			}
			app.Log.event( "GIT_BACKUP", "Copia alineada con GitHub desde " + state
					+ ( snapshotBranch.isEmpty() ? " sin nada que guardar" : ", guardada en " + snapshotBranch ) );
			result = AlignmentResult.recovered( state, snapshotBranch );
		}
		while( false );
		return result;
	}

	/**
	 * true si el remoto va por delante, false si es el local, null si divergen o
	 * la comparación no pudo hacerse.
	 *
	 * @deprecated usa {@link #syncState(Path)}: este contrato no distingue una
	 *             divergencia real de un fallo de red, y esa diferencia decide si
	 *             hay que rescatar el mundo o simplemente reintentar.
	 */
	@Deprecated
	public static Boolean isRemoteRepoHeadFordward( Path repoPath )
	{
		Boolean result = null;
		do
		{
			Map<String, String> userdata;
			try
			{
				userdata = TokenStore.getSavedUserData();
			}
			catch( Exception invalidSession )
			{
				result = false;
				break;
			}

			UsernamePasswordCredentialsProvider credentials = new UsernamePasswordCredentialsProvider( userdata.get( "nickname" ),
					userdata.get( "token" ) );

			try (Git git = Git.open( repoPath.toFile() ))
			{
				git.fetch().setCredentialsProvider( credentials ).setTimeout( REMOTE_GIT_TIMEOUT_SECONDS ).call();

				Repository repo = git.getRepository();
				String branch = repo.getBranch();
				ObjectId local = repo.resolve( "HEAD" );
				ObjectId remote = repo.resolve( "refs/remotes/origin/" + branch );

				try (RevWalk walk = new RevWalk( repo ))
				{
					RevCommit localCommit = walk.parseCommit( local );
					RevCommit remoteCommit = walk.parseCommit( remote );

					if( walk.isMergedInto( localCommit, remoteCommit ) )
					{
						result = true;
						break;
					}
					if( walk.isMergedInto( remoteCommit, localCommit ) )
					{
						result = false;
						break;
					}
				}
			}
			catch( Exception compareFailure )
			{
				// Historias divergentes o remoto inalcanzable: null significa "no lo se",
				// y quien llama debe tratarlo distinto de un true/false
				app.Log.event( "GIT_BACKUP", "No se pudo comparar el HEAD local con el remoto en " + repoPath, compareFailure );
			}
		} while( false );
		return result;
	}

	/** Solo hace pull con el árbol limpio: un merge sobre cambios locales podría perderlos. */
	public static boolean pull( Path repoPath )
	{
		return pull( repoPath, false );
	}

	/**
	 * Variante para llamadores que ACABAN de dejar el árbol limpio (un
	 * commitAndPush confirmado): con {@code treeConfirmedClean} se ahorra el
	 * status de JGit, que recorre el mundo entero y es caro justo al arrancar.
	 */
	public static boolean pull( Path repoPath, boolean treeConfirmedClean )
	{
		try
		{
			return pullInternal( repoPath, treeConfirmedClean );
		}
		finally
		{
			app.TransferProgress.done();
		}
	}

	private static boolean pullInternal( Path repoPath, boolean treeConfirmedClean )
	{
		boolean result;
		do
		{
			Map<String, String> userdata;
			try
			{
				userdata = TokenStore.getSavedUserData();
			}
			catch( Exception invalidSession )
			{
				result = false;
				break;
			}

			UsernamePasswordCredentialsProvider credentials = new UsernamePasswordCredentialsProvider( userdata.get( "nickname" ),
					userdata.get( "token" ) );

			try (Git git = Git.open( repoPath.toFile() ))
			{
				if( !hasRemoteOrigin( repoPath )
						|| (!treeConfirmedClean && !git.status().call().isClean()) )
				{
					result = false;
					break;
				}
				PullResult pullResult = git.pull()
						.setCredentialsProvider( credentials )
						.setTimeout( REMOTE_GIT_TIMEOUT_SECONDS )
						.setProgressMonitor( app.TransferProgress.monitorFor( tr( "Pulling world" ) ) )
						.call();
				result = pullResult.isSuccessful();
			}
			catch( Exception pullFailure )
			{
				app.Log.event( "GIT_BACKUP", "No se pudo actualizar " + repoPath + " desde GitHub", pullFailure );
				result = false;
			}
		} while( false );
		return result;
	}

	/**
	 * Cierto cuando HEAD ya está contenido en {@code origin/<rama>}, es decir,
	 * cuando no hay ningún commit local sin subir que un reset fuera a tirar.
	 * Ante la duda devuelve false: preferimos crear una rama de snapshot que
	 * sobre a perder trabajo por no haberla creado.
	 */
	private static boolean isAncestorOfRemote( Git git, String branch )
	{
		boolean result = false;
		try
		{
			Repository repo = git.getRepository();
			ObjectId local = repo.resolve( "HEAD" );
			ObjectId remote = repo.resolve( "refs/remotes/origin/" + branch );
			if( local == null )
				return true;
			if( remote == null )
				return false;
			try (RevWalk walk = new RevWalk( repo ))
			{
				result = walk.isMergedInto( walk.parseCommit( local ), walk.parseCommit( remote ) );
			}
		}
		catch( Exception compareFailure )
		{
			app.Log.event( "GIT_BACKUP", "No se pudo comprobar si HEAD ya estaba en el remoto", compareFailure );
		}
		return result;
	}

	/** El pull manual se niega con el árbol sucio; esto deja al llamador explicar el porqué. */
	public static boolean hasLocalChanges( Path repoPath )
	{
		boolean result = false;
		try (Git git = Git.open( repoPath.toFile() ))
		{
			result = !git.status().call().isClean();
		}
		catch( Exception statusFailure )
		{
			app.Log.event( "GIT_BACKUP", "No se pudo comprobar el estado local de " + repoPath, statusFailure );
		}
		return result;
	}

	/**
	 * Rescate del pull: cuando el mundo local tiene cambios que nunca llegaron a
	 * respaldarse (una sesión cerrada a las bravas, por ejemplo), el estado actual
	 * se conserva ÍNTEGRO en una rama local de snapshot y la rama de trabajo
	 * vuelve al último mundo confirmado en GitHub. No se borra nada: el snapshot
	 * queda en el propio repositorio por si hiciera falta recuperarlo.
	 *
	 * @return el nombre de la rama snapshot creada (o cadena vacía si el árbol ya
	 *         estaba limpio), o {@code null} si la operación no pudo completarse.
	 */
	public static String snapshotLocalChangesAndTakeRemote( Path repoPath )
	{
		String result = null;
		do
		{
			Map<String, String> userdata;
			try
			{
				userdata = TokenStore.getSavedUserData();
			}
			catch( Exception invalidSession )
			{
				break;
			}

			UsernamePasswordCredentialsProvider credentials = new UsernamePasswordCredentialsProvider( userdata.get( "nickname" ),
					userdata.get( "token" ) );

			try (Git git = Git.open( repoPath.toFile() ))
			{
				WorldCopies.finishInterrupted( git );
				removeAbandonedLocks( git.getRepository() );
				leaveInterruptedRebase( git );
				git.fetch().setCredentialsProvider( credentials ).setTimeout( REMOTE_GIT_TIMEOUT_SECONDS ).call();

				Repository repo = git.getRepository();
				String branch = repo.getBranch();
				if( repo.resolve( "refs/remotes/origin/" + branch ) == null )
					break;

				boolean treeIsDirty = !git.status().call().isClean();
				// Commits propios que nunca llegaron a GitHub. Mirar solo el arbol
				// sucio no bastaba: tras un respaldo rechazado el arbol queda LIMPIO
				// con commits por delante, y el reset de abajo los dejaba sin ninguna
				// rama apuntandolos, es decir, perdidos sin avisar
				boolean hasUnpushedCommits = !isAncestorOfRemote( git, branch );
				String snapshotBranch = "";
				if( treeIsDirty || hasUnpushedCommits )
				{
					if( treeIsDirty )
					{
						// Todo lo local (nuevo, modificado y borrado) queda en un commit...
						git.add().addFilepattern( "." ).call();
						git.add().addFilepattern( "." ).setUpdate( true ).call();
						git.commit()
								.setAuthor( userdata.get( "nickname" ), userdata.get( "email" ) )
								.setCommitter( userdata.get( "nickname" ), userdata.get( "email" ) )
								.setMessage( "Local snapshot before taking the remote world on " + LocalDate.now() )
								.call();
					}
					// ...apuntado por una rama local que nunca se sube al remoto
					snapshotBranch = "endershare-local-snapshot-" + java.time.LocalDateTime.now()
							.format( java.time.format.DateTimeFormatter.ofPattern( "yyyyMMdd-HHmmss" ) );
					git.branchCreate().setName( snapshotBranch ).call();
				}

				// La rama de trabajo vuelve al último mundo confirmado del remoto; lo
				// recién commiteado sobrevive en la rama snapshot
				git.reset().setMode( org.eclipse.jgit.api.ResetCommand.ResetType.HARD )
						.setRef( "refs/remotes/origin/" + branch )
						.call();
				result = snapshotBranch;
			}
			catch( Exception rescueFailure )
			{
				app.Log.event( "GIT_BACKUP", "El rescate del pull en " + repoPath + " no pudo completarse", rescueFailure );
			}
		} while( false );
		return result;
	}

	// ---- FASE 8 — Utilidades HTTP y de rutas -------------------------------

	static HttpRequest.Builder authenticatedRequest( String url, String token )
	{
		return HttpRequest.newBuilder()
				.uri( URI.create( url ) )
				.timeout( REQUEST_TIMEOUT )
				.header( "Authorization", "Bearer " + token )
				.header( "User-Agent", "Peer_To_Peer_Minecraft_Server_System/1.0" )
				.header( "Accept", "application/vnd.github+json" )
				.header( "X-GitHub-Api-Version", "2022-11-28" );
	}

	/** La base se puede sobreescribir por propiedad para poder apuntar a un servidor de pruebas. */
	static String githubApiBase()
	{
		String base = System.getProperty( GITHUB_API_PROPERTY, "https://api.github.com" );
		return base.endsWith( "/" ) ? base.substring( 0, base.length() - 1 ) : base;
	}

	private static Path joinedReposPath()
	{
		return app.AppPaths.dataFile( "joined_repos.properties" );
	}

	/** URLEncoder codifica el espacio como '+', que en una ruta no vale. */
	public static String encodePathSegment( String value )
	{
		return URLEncoder.encode( value, StandardCharsets.UTF_8 ).replace( "+", "%20" );
	}

	private static boolean isBlank( String value )
	{
		return value == null || value.trim().isEmpty();
	}
}
