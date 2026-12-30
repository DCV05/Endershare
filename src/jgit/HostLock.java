package jgit;

import static app.Texts.tr;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Candado de hosting de un mundo: UN fichero {@code endershare.json} en la raiz
 * del repositorio, en su rama por defecto, junto al mundo. Dice quien hostea,
 * desde cuando y en que direccion, y quien tiene ganas de jugar.
 *
 * <p>Sin rama aparte y sin latidos: el fichero se escribe dos veces por sesion
 * (START y STOP) y ya. La prueba de vida del host no es una fecha sino el
 * propio server: si contesta al ping de Minecraft en la direccion publicada,
 * esta vivo; si lleva {@link #UNREACHABLE_TAKEOVER_SECONDS} sin contestar, el
 * candado se puede tomar. Un host sin direccion publicada no se puede
 * comprobar, y ahi la decision de tomarlo es de la persona.</p>
 *
 * <p>Cada escritura pasa por la Contents API con el sha del fichero esperado:
 * cuando dos peers compiten, solo un PUT entra y el perdedor recibe un
 * conflicto en vez de pisar el candado del otro. Eso convierte a GitHub en el
 * arbitro, igual que antes.</p>
 *
 * <p>El fichero es ademas la marca de "este repo es un mundo Endershare": el
 * descubrimiento de mundos lo busca por nombre.</p>
 *
 * <p>Las versiones hasta la 1.8.5 no conocen este fichero: para que ellas y las
 * de ahora se vean, cada paso se da tambien en {@link OldVersionsLock}.</p>
 */
public final class HostLock
{

	// ---- FASE 1 — Contrato del candado -------------------------------------

	/** Nombre fijo: lo leen TODOS los peers; cambiarlo dejaria ciego al que no haya actualizado. */
	public static final String LOCK_FILE_PATH = "endershare.json";
	/** Un host cuyo server no contesta durante este tiempo se da por caido. */
	public static final long UNREACHABLE_TAKEOVER_SECONDS = 600;
	/** Las ganas de jugar caducan solas: no tiene sentido avisar de una de ayer. */
	static final long WANT_TO_PLAY_MAX_AGE_SECONDS = 3600;

	/** Un peer que pulso WANT TO PLAY, con la hora a la que lo hizo. */
	public record WantToPlay( String nick, Instant at )
	{
	}

	/**
	 * Estado del candado. {@code reachable} solo tiene sentido con {@code locked};
	 * {@code stale} es "hay host apuntado pero su server lleva demasiado sin
	 * contestar" y autoriza el relevo automatico.
	 */
	public record Status( boolean locked, boolean mine, boolean stale, boolean reachable, String hostNickname,
			Instant since, String contentSha, HostDetails details, List<WantToPlay> wantsToPlay, boolean known )
	{
		public Status( boolean locked, boolean mine, boolean stale, boolean reachable, String hostNickname,
				Instant since, String contentSha, HostDetails details, List<WantToPlay> wantsToPlay )
		{
			this( locked, mine, stale, reachable, hostNickname, since, contentSha, details, wantsToPlay, true );
		}

		/** GitHub no ha contestado: ni libre ni ocupado. Darlo por libre invitaba a abrir el mundo de otro. */
		static Status unknown()
		{
			return new Status( false, false, false, false, null, null, null, HostDetails.empty(), List.of(), false );
		}

		/** Nadie hostea: GitHub ha contestado y no hay fichero. */
		static Status free()
		{
			return new Status( false, false, false, false, null, null, null, HostDetails.empty(), List.of() );
		}

		static Status free( String contentSha, List<WantToPlay> wantsToPlay )
		{
			return new Status( false, false, false, false, null, null, contentSha, HostDetails.empty(), wantsToPlay );
		}
	}

	/**
	 * Datos que el host publica junto al candado: direccion publica, aforo y
	 * version. Direccion y version salen del fichero; los jugadores, del ping en
	 * vivo al server (o -1 si no contesta).
	 */
	public record HostDetails( String tunnelAddress, int onlinePlayers, int maxPlayers, String minecraftVersion )
	{
		public static HostDetails empty()
		{
			return new HostDetails( null, -1, -1, null );
		}
	}

	/**
	 * @param canTakeOver el host apuntado no contesta (o no publico direccion):
	 *            la persona puede decidir relevarlo con {@link #acquire(String, boolean)}
	 */
	public record AcquireResult( boolean acquired, boolean blockedByPeer, boolean canTakeOver, String message )
	{
	}

	// El host que arranca la deja antes de reclamar el candado; los peers solo la leen
	private static volatile HostDetails publishedDetails = HostDetails.empty();
	// Prueba de vida; los tests la sustituyen por un stub sin red
	private static volatile Function<String, app.ServerPing.Result> pinger = app.ServerPing::ping;
	// Desde cuando no contesta cada host apuntado, para medir el relevo con tiempo
	// LOCAL transcurrido (dos observaciones del mismo reloj: la hora mal puesta no afecta)
	private static final Map<String, UnreachableMark> unreachableByRepo = new ConcurrentHashMap<>();
	// Hosts que han contestado alguna vez: solo de ellos se puede decir que han dejado
	// de contestar. Quien juega por VPN con el router cerrado no contesta nunca desde
	// fuera, y darlo por caido dejaba a dos personas abrir el mismo mundo
	private static final java.util.Set<String> answeredHosts = ConcurrentHashMap.newKeySet();

	private record UnreachableMark( String hostKey, Instant firstFailure )
	{
	}

	private HostLock()
	{
	}

	public static void publishDetails( HostDetails details )
	{
		publishedDetails = details == null ? HostDetails.empty() : details;
	}

	public static void clearPublishedDetails()
	{
		publishedDetails = HostDetails.empty();
	}

	/** Solo para tests (tambien los E2E de otro paquete): sustituye el ping real; {@code null} restaura el de verdad. */
	public static void setPingerForTests( Function<String, app.ServerPing.Result> stub )
	{
		pinger = stub == null ? app.ServerPing::ping : stub;
		unreachableByRepo.clear();
		answeredHosts.clear();
		takeoverSeconds = UNREACHABLE_TAKEOVER_SECONDS;
	}

	// Plazo de relevo vigente; los tests lo acortan para no esperar diez minutos
	private static volatile long takeoverSeconds = UNREACHABLE_TAKEOVER_SECONDS;

	/** Solo para tests: acorta el plazo tras el que un host mudo se da por caido. */
	public static void setTakeoverSecondsForTests( long seconds )
	{
		takeoverSeconds = seconds;
	}

	// ---- FASE 2 — Ciclo de vida del candado --------------------------------

	/** Reclama el rol de host sin relevar a nadie que pueda estar vivo. */
	public static AcquireResult acquire( String repoFullName )
	{
		return acquire( repoFullName, false );
	}

	/**
	 * Reclama el rol de host. Con {@code takeOver} se releva a un host que no
	 * contesta aunque no haya pasado el plazo: es la decision de la persona, y
	 * nunca vale contra un host que SI contesta.
	 */
	public static AcquireResult acquire( String repoFullName, boolean takeOver )
	{
		AcquireResult result;
		do
		{
			Map<String, String> userData;
			try
			{
				userData = TokenStore.getSavedUserData();
			}
			catch( Exception invalidSession )
			{
				result = new AcquireResult( false, false, false, tr( "Sign into GitHub again before hosting." ) );
				break;
			}

			String token = userData.get( "token" );
			String nickname = userData.get( "nickname" );
			try
			{
				Status current = read( repoFullName, token, nickname );
				if( current.locked() && !current.mine() && !current.stale() && !(takeOver && !current.reachable()) )
				{
					result = new AcquireResult( false, true, !current.reachable(), refusalMessage( current ) );
					break;
				}
				// Quien usa una version vieja deja su aviso en otro sitio. No se le releva:
				// su plazo caduca solo en un cuarto de hora si de verdad ya no esta
				OldVersionsLock.Held oldHost = OldVersionsLock.read( repoFullName, token );
				if( oldHost.blocks( nickname ) )
				{
					result = new AcquireResult( false, true, false, oldVersionMessage( oldHost ) );
					break;
				}

				int statusCode = writeLock( repoFullName, token,
						lockJson( nickname, Instant.now(), publishedDetails, current.wantsToPlay() ),
						current.contentSha(), "Endershare: " + nickname + " is hosting" );
				if( statusCode == 200 || statusCode == 201 )
				{
					String how;
					if( !current.locked() )
						how = tr( "You are now the host of this world." );
					else if( current.mine() )
						how = tr( "Resumed your own hosting session." );
					else
						how = tr( "You now have the world open instead of {0}, who was not answering.", current.hostNickname() );
					OldVersionsLock.Held faster = tellOldVersions( repoFullName, token, nickname );
					if( faster != null )
					{
						// Una version vieja lo ha abierto entre la lectura y la escritura: se
						// suelta lo nuestro, porque ella no va a enterarse
						Status claimed = read( repoFullName, token, nickname );
						if( claimed.mine() )
							writeLock( repoFullName, token, lockJson( null, null, HostDetails.empty(), claimed.wantsToPlay() ),
									claimed.contentSha(), "Endershare: world is free to host" );
						result = new AcquireResult( false, true, false, oldVersionMessage( faster ) );
						break;
					}
					keepOldVersionsOut( repoFullName );
					result = new AcquireResult( true, false, false, how );
					break;
				}
				if( statusCode == 409 || statusCode == 422 )
				{
					// Otro peer gano la carrera entre la lectura y el PUT: GitHub arbitro
					// por nosotros, asi que releemos para nombrar al ganador de verdad
					Status winner = read( repoFullName, token, nickname );
					if( winner.locked() && !winner.mine() )
						result = new AcquireResult( false, true, !winner.reachable(), refusalMessage( winner ) );
					else
						result = new AcquireResult( false, false, false, tr( "The host file changed while claiming it. Try again." ) );
					break;
				}

				result = new AcquireResult( false, false, false, tr( "GitHub error {0}.", statusCode ) );
			}
			catch( Exception arbitrationFailure )
			{
				// Sin arbitraje no se arranca: dos servidores sobre el mismo mundo
				// corrompen el historial, y eso no tiene vuelta atras
				app.Log.event( "HOST_LOCK", "No se pudo reclamar el hosting de " + repoFullName, arbitrationFailure );
				result = new AcquireResult( false, false, false,
						tr( "GitHub could not be reached to check who is hosting. The server was not started to avoid a hosting conflict." ) );
			}
		} while( false );
		return result;
	}

	/**
	 * Deja el mundo libre justo tras el backup de parada. El fichero se queda
	 * (con {@code host: null}) porque ademas marca el repo como mundo Endershare.
	 * Nunca libera el hosting de otro peer.
	 */
	public static boolean release( String repoFullName )
	{
		boolean result;
		stopKeepingOldVersionsOut();
		do
		{
			try
			{
				Map<String, String> userData = TokenStore.getSavedUserData();
				String token = userData.get( "token" );
				String nickname = userData.get( "nickname" );

				Status current = read( repoFullName, token, nickname );
				if( !current.locked() )
				{
					// Ya no hay nada que liberar: el objetivo se cumple igual
					result = true;
					break;
				}
				if( !current.mine() )
				{
					result = false;
					break;
				}
				int statusCode = writeLock( repoFullName, token, lockJson( null, null, HostDetails.empty(), List.of() ),
						current.contentSha(), "Endershare: world is free to host" );
				result = statusCode == 200 || statusCode == 201;
				if( result )
					takeOldNoticeAway( repoFullName, token, nickname );
			}
			catch( Exception releaseFailure )
			{
				// Si no se pudo escribir, el server apagado dejara de contestar y el
				// candado caducara por si solo
				app.Log.event( "HOST_LOCK", "No se pudo liberar el hosting de " + repoFullName, releaseFailure );
				result = false;
			}
		} while( false );
		return result;
	}

	/**
	 * Apunta a este peer en la lista de "quiero jugar" del mundo, para que el
	 * resto lo vea en el tablero. Poda las entradas caducadas de paso.
	 */
	public static boolean wantToPlay( String repoFullName )
	{
		boolean result = false;
		try
		{
			Map<String, String> userData = TokenStore.getSavedUserData();
			String token = userData.get( "token" );
			String nickname = userData.get( "nickname" );

			Status current = read( repoFullName, token, nickname );
			List<WantToPlay> wants = new ArrayList<>();
			for( WantToPlay want : current.wantsToPlay() )
			{
				if( !nickname.equalsIgnoreCase( want.nick() ) )
					wants.add( want );
			}
			wants.add( new WantToPlay( nickname, Instant.now() ) );
			HostDetails details = current.locked() ? current.details() : HostDetails.empty();
			int statusCode = writeLock( repoFullName, token,
					lockJson( current.hostNickname(), current.since(), details, wants ),
					current.contentSha(), "Endershare: " + nickname + " wants to play" );
			result = statusCode == 200 || statusCode == 201;
		}
		catch( Exception publishFailure )
		{
			// Es informativo: un fallo aqui no rompe nada
			app.Log.event( "HOST_LOCK", "No se pudo publicar 'quiero jugar' en " + repoFullName, publishFailure );
		}
		return result;
	}

	// ---- FASE 3 — Que las versiones viejas tambien se enteren ---------------

	private static ScheduledExecutorService oldVersionsRefresher;

	/**
	 * Deja nuestro aviso donde lo leen las versiones viejas.
	 *
	 * @return quien se ha adelantado con una de ellas, o {@code null} si nadie
	 */
	private static OldVersionsLock.Held tellOldVersions( String repoFullName, String token, String nickname )
	{
		OldVersionsLock.Held result = null;
		try
		{
			if( !OldVersionsLock.hold( repoFullName, token, nickname, publishedDetails ) )
			{
				OldVersionsLock.Held current = OldVersionsLock.read( repoFullName, token );
				if( current.blocks( nickname ) )
					result = current;
				else
					app.Log.event( "HOST_LOCK", "Las versiones viejas no veran abierto " + repoFullName + " hasta el siguiente aviso" );
			}
		}
		catch( Exception noticeFailure )
		{
			// El candado de verdad ya es nuestro: esto se repite en la siguiente renovacion
			app.Log.event( "HOST_LOCK", "No se pudo avisar a las versiones viejas de " + repoFullName, noticeFailure );
		}
		return result;
	}

	private static void takeOldNoticeAway( String repoFullName, String token, String nickname )
	{
		try
		{
			OldVersionsLock.release( repoFullName, token, nickname );
		}
		catch( Exception noticeFailure )
		{
			// El mundo ya esta libre; a las versiones viejas se les caduca solo
			app.Log.event( "HOST_LOCK", "No se pudo retirar el aviso para versiones viejas de " + repoFullName, noticeFailure );
		}
	}

	/** El aviso viejo caduca: mientras el mundo este abierto se renueva cada hora. */
	private static synchronized void keepOldVersionsOut( String repoFullName )
	{
		stopKeepingOldVersionsOut();
		oldVersionsRefresher = Executors.newSingleThreadScheduledExecutor( work ->
		{
			Thread refresher = new Thread( work, "endershare-old-versions-notice" );
			refresher.setDaemon( true );
			return refresher;
		} );
		oldVersionsRefresher.scheduleWithFixedDelay( () -> renewOldNotice( repoFullName ),
				OldVersionsLock.REFRESH_SECONDS, OldVersionsLock.REFRESH_SECONDS, TimeUnit.SECONDS );
	}

	/** Una renovacion. Si el mundo ya no es nuestro, porque otro nos ha relevado, no se vuelve a poner a nuestro nombre. */
	static void renewOldNotice( String repoFullName )
	{
		try
		{
			Map<String, String> userData = TokenStore.getSavedUserData();
			String token = userData.get( "token" );
			String nickname = userData.get( "nickname" );
			if( read( repoFullName, token, nickname ).mine() )
				tellOldVersions( repoFullName, token, nickname );
			else
				stopKeepingOldVersionsOut();
		}
		catch( Exception renewalFailure )
		{
			app.Log.event( "HOST_LOCK", "No se pudo renovar el aviso para versiones viejas de " + repoFullName, renewalFailure );
		}
	}

	private static synchronized void stopKeepingOldVersionsOut()
	{
		if( oldVersionsRefresher != null )
			oldVersionsRefresher.shutdownNow();
		oldVersionsRefresher = null;
	}

	/** Lo que se ensena de un mundo que tiene abierto alguien con una version vieja. */
	private static Status seenThroughOldVersions( Status current, String repoFullName, String token, String nickname ) throws Exception
	{
		Status result = current;
		if( !current.locked() )
		{
			OldVersionsLock.Held oldHost = OldVersionsLock.read( repoFullName, token );
			if( oldHost.blocks( nickname ) )
			{
				String address = oldHost.details().tunnelAddress();
				boolean answers = address != null && !address.isBlank() && pinger.apply( address ).reachable();
				result = new Status( true, false, false, answers, oldHost.host(), oldHost.since(), current.contentSha(),
						oldHost.details(), current.wantsToPlay() );
			}
		}
		return result;
	}

	// ---- FASE 4 — Lectura y prueba de vida ---------------------------------

	/** Estado del candado para la interfaz, nunca para decidir si se hostea. */
	public static Status readStatus( String repoFullName )
	{
		Status result;
		try
		{
			Map<String, String> userData = TokenStore.getSavedUserData();
			String token = userData.get( "token" );
			String nickname = userData.get( "nickname" );
			result = seenThroughOldVersions( read( repoFullName, token, nickname ), repoFullName, token, nickname );
		}
		catch( Exception readFailure )
		{
			app.Log.event( "HOST_LOCK", "No se pudo leer el fichero de hosting de " + repoFullName, readFailure );
			result = Status.unknown();
		}
		return result;
	}

	static Status read( String repoFullName, String token, String myNickname ) throws Exception
	{
		Status result;
		do
		{
			HttpRequest request = GitUtils.authenticatedRequest( contentsUrl( repoFullName ), token ).GET().build();
			HttpResponse<String> response = GitUtils.HTTP_CLIENT.send( request, HttpResponse.BodyHandlers.ofString() );
			if( response.statusCode() == 404 )
			{
				// Sin fichero no hay host: nadie ha hosteado nunca este mundo desde la app
				result = Status.free();
				break;
			}
			// Un error distinto de 404 NO es "libre": propagarlo evita que dos peers
			// se crean host porque GitHub devolvio un 500
			if( response.statusCode() != 200 )
				throw new IllegalStateException( "Host file read failed: HTTP " + response.statusCode() );

			JsonNode file = GitUtils.JSON_MAPPER.readTree( response.body() );
			String contentSha = file.path( "sha" ).asText( null );
			String encoded = file.path( "content" ).asText( "" ).replace( "\n", "" ).replace( "\r", "" );
			byte[] decoded = Base64.getDecoder().decode( encoded );
			JsonNode lock = GitUtils.JSON_MAPPER.readTree( new String( decoded, StandardCharsets.UTF_8 ) );

			List<WantToPlay> wants = wantsFrom( lock );
			String host = lock.path( "host" ).asText( null );
			if( host == null || host.isBlank() )
			{
				unreachableByRepo.remove( repoFullName );
				result = Status.free( contentSha, wants );
				break;
			}
			Instant since = parseInstant( lock.path( "since" ).asText( null ) );
			HostDetails published = detailsFrom( lock );

			// La prueba de vida: el server del host contesta o no contesta
			app.ServerPing.Result ping = published.tunnelAddress() == null || published.tunnelAddress().isBlank()
					? app.ServerPing.Result.unreachable()
					: pinger.apply( published.tunnelAddress() );
			String hostKey = repoFullName + "|" + host + "|" + since;
			boolean stale = !ping.reachable() && answeredHosts.contains( hostKey )
					&& unreachableFor( repoFullName, hostKey ) >= takeoverSeconds;
			if( ping.reachable() )
			{
				answeredHosts.add( hostKey );
				unreachableByRepo.remove( repoFullName );
			}

			HostDetails live = new HostDetails( published.tunnelAddress(),
					ping.reachable() ? ping.onlinePlayers() : -1,
					ping.reachable() ? ping.maxPlayers() : -1,
					ping.reachable() && ping.version() != null ? ping.version() : published.minecraftVersion() );
			boolean mine = host.equals( myNickname );
			result = new Status( true, mine, stale, ping.reachable(), host, since, contentSha, live, wants );
		} while( false );
		return result;
	}

	/** Segundos que lleva sin contestar el host apuntado; empieza a contar en la primera falta. */
	private static long unreachableFor( String repoFullName, String hostKey )
	{
		Instant now = Instant.now();
		UnreachableMark mark = unreachableByRepo.compute( repoFullName, ( repo, known ) ->
				known == null || !known.hostKey().equals( hostKey ) ? new UnreachableMark( hostKey, now ) : known );
		return Duration.between( mark.firstFailure(), now ).getSeconds();
	}

	// ---- FASE 5 — Formato del fichero --------------------------------------

	private static int writeLock( String repoFullName, String token, ObjectNode lock, String expectedSha,
			String commitMessage ) throws Exception
	{
		String encoded = Base64.getEncoder().encodeToString(
				GitUtils.JSON_MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString( lock ).getBytes( StandardCharsets.UTF_8 ) );
		ObjectNode body = GitUtils.JSON_MAPPER.createObjectNode()
				.put( "message", commitMessage )
				.put( "content", encoded );
		// Mandar el sha esperado es lo que hace atomica la operacion: sin el, un PUT
		// ciego pisaria lo que otro peer acaba de escribir
		if( expectedSha != null )
			body.put( "sha", expectedSha );

		HttpRequest request = GitUtils.authenticatedRequest( contentsUrl( repoFullName ), token )
				.PUT( HttpRequest.BodyPublishers.ofString( body.toString() ) )
				.header( "Content-Type", "application/json" )
				.build();
		return GitUtils.HTTP_CLIENT.send( request, HttpResponse.BodyHandlers.ofString() ).statusCode();
	}

	/** Cuerpo del fichero. Visible para tests: es el contrato entre host e invitados. */
	static ObjectNode lockJson( String hostNickname, Instant since, HostDetails details, List<WantToPlay> wants )
	{
		ObjectNode lock = GitUtils.JSON_MAPPER.createObjectNode();
		if( hostNickname == null || hostNickname.isBlank() )
		{
			lock.putNull( "host" );
		}
		else
		{
			lock.put( "host", hostNickname );
			lock.put( "since", (since == null ? Instant.now() : since).toString() );
			// Campos opcionales: solo se escriben cuando hay dato
			if( details.tunnelAddress() != null && !details.tunnelAddress().isBlank() )
				lock.put( "address", details.tunnelAddress() );
			if( details.minecraftVersion() != null && !details.minecraftVersion().isBlank() )
				lock.put( "mc_version", details.minecraftVersion() );
		}
		Instant cutoff = Instant.now().minusSeconds( WANT_TO_PLAY_MAX_AGE_SECONDS );
		ArrayNode wanting = lock.putArray( "wants_to_play" );
		for( WantToPlay want : wants )
		{
			if( want.at() != null && want.at().isAfter( cutoff ) )
				wanting.addObject().put( "nick", want.nick() ).put( "at", want.at().toString() );
		}
		return lock;
	}

	/** Lado lector: tolera ficheros sin ninguno de los campos opcionales. */
	static HostDetails detailsFrom( JsonNode lock )
	{
		return new HostDetails( lock.path( "address" ).asText( null ), -1, -1, lock.path( "mc_version" ).asText( null ) );
	}

	static List<WantToPlay> wantsFrom( JsonNode lock )
	{
		List<WantToPlay> wants = new ArrayList<>();
		Instant cutoff = Instant.now().minusSeconds( WANT_TO_PLAY_MAX_AGE_SECONDS );
		for( JsonNode want : lock.path( "wants_to_play" ) )
		{
			String nick = want.path( "nick" ).asText( null );
			Instant at = parseInstant( want.path( "at" ).asText( null ) );
			if( nick != null && at != null && at.isAfter( cutoff ) )
				wants.add( new WantToPlay( nick, at ) );
		}
		return List.copyOf( wants );
	}

	private static Instant parseInstant( String text )
	{
		Instant result = null;
		if( text != null )
		{
			try
			{
				result = Instant.parse( text );
			}
			catch( RuntimeException notAnInstant )
			{
				// Fecha ilegible = sin fecha; el candado sigue valiendo
			}
		}
		return result;
	}

	// ---- FASE 6 — Mensajes y URLs ------------------------------------------

	private static String refusalMessage( Status status )
	{
		String since = view.components.When.at( status.since() );
		String address = status.details() == null ? null : status.details().tunnelAddress();
		if( !status.reachable() )
			return tr( "{0} has it open since {1}, but the server is not answering.", status.hostNickname(), since );
		return address == null || address.isBlank()
				? tr( "{0} has it open since {1}.", status.hostNickname(), since )
				: tr( "{0} has it open since {1}. You can go in at {2}.", status.hostNickname(), since, address );
	}

	private static String oldVersionMessage( OldVersionsLock.Held oldHost )
	{
		return tr( "{0} has it open with an old version of Endershare. Ask them to close it and install the latest one.", oldHost.host() );
	}

	private static String contentsUrl( String repoFullName )
	{
		return GitUtils.githubApiBase() + "/repos/" + encodedRepo( repoFullName ) + "/contents/" + LOCK_FILE_PATH;
	}

	/** Owner y nombre se codifican por separado: la barra que los une no debe escaparse. */
	public static String encodedRepo( String repoFullName )
	{
		int slash = repoFullName.indexOf( '/' );
		String owner = repoFullName.substring( 0, slash );
		String name = repoFullName.substring( slash + 1 );
		return GitUtils.encodePathSegment( owner ) + "/" + GitUtils.encodePathSegment( name );
	}
}
