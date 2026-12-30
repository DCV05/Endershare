package jgit;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * El aviso de «lo tengo abierto» tal y como lo leen y escriben las versiones
 * hasta la 1.8.5: un fichero propio en la rama {@code host-lock}, con latidos.
 *
 * <p>{@link HostLock} lo cambió de sitio en septiembre y las dos familias
 * dejaron de verse. El 30-dic-2026 una 1.8.5 y una 1.10.0 tuvieron el mismo
 * mundo abierto cuatro horas, cada una con su aviso puesto y sin ver el de la
 * otra. Por eso quien hospeda lo deja también aquí, y quien va a abrir mira
 * también aquí. Con {@code endershare.json} manda siempre {@link HostLock};
 * esto solo existe para quien no ha actualizado.</p>
 */
final class OldVersionsLock
{

	// ---- FASE 1 — Contrato, el de la 1.8.5 ----------------------------------

	static final String LOCK_BRANCH = "host-lock";
	static final String LOCK_FILE_PATH = "p2pmss/host-lock.json";
	/** Lo que una version vieja espera sin noticias antes de darlo por libre. */
	static final long LEASE_SECONDS = 3 * 3600;
	/** Cada cuanto se renueva: tres avisos por plazo, y pocos commits en esa rama. */
	static final long REFRESH_SECONDS = 3600;
	private static final long OLD_DEFAULT_LEASE_SECONDS = 900;
	/** Marca de que lo ha escrito una version nueva: entre nuevas manda endershare.json. */
	private static final String WRITTEN_BY = "written_by";

	/**
	 * @param host       quien lo tiene, o {@code null} si no hay aviso
	 * @param fresh      si sigue dentro de su plazo, con la hora de GitHub
	 * @param fromOldApp si lo escribio una version vieja
	 */
	record Held( String host, boolean fresh, boolean fromOldApp, Instant since, HostLock.HostDetails details, String contentSha )
	{
		static Held nobody()
		{
			return new Held( null, false, false, null, HostLock.HostDetails.empty(), null );
		}

		/** Otra persona, con una version vieja, lo tiene abierto ahora mismo. */
		boolean blocks( String myNickname )
		{
			return host != null && fresh && fromOldApp && !host.equalsIgnoreCase( myNickname );
		}
	}

	private OldVersionsLock()
	{
	}

	// ---- FASE 2 — Lectura ----------------------------------------------------

	static Held read( String repoFullName, String token ) throws Exception
	{
		Held result;
		do
		{
			HttpResponse<String> response = send( GitUtils.authenticatedRequest(
					contentsUrl( repoFullName ) + "?ref=" + LOCK_BRANCH, token ).GET().build() );
			if( response.statusCode() == 404 )
			{
				result = Held.nobody();
				break;
			}
			// Igual que en HostLock: un fallo de GitHub no es «libre»
			if( response.statusCode() != 200 )
				throw new IllegalStateException( "Old host lock read failed: HTTP " + response.statusCode() );

			JsonNode file = GitUtils.JSON_MAPPER.readTree( response.body() );
			String encoded = file.path( "content" ).asText( "" ).replace( "\n", "" ).replace( "\r", "" );
			String text = new String( Base64.getDecoder().decode( encoded ), StandardCharsets.UTF_8 );
			JsonNode lease = GitUtils.JSON_MAPPER.readTree( text );
			long leaseSeconds = lease.path( "lease_seconds" ).asLong( OLD_DEFAULT_LEASE_SECONDS );
			long ageSeconds = secondsSinceLastWrite( repoFullName, token );

			result = new Held( lease.path( "host_nickname" ).asText( null ),
					ageSeconds >= 0 && ageSeconds <= leaseSeconds,
					lease.path( WRITTEN_BY ).isMissingNode(),
					Instant.now().minusSeconds( Math.max( 0, ageSeconds ) ),
					new HostLock.HostDetails( lease.path( "tunnel_address" ).asText( null ), -1, -1,
							lease.path( "minecraft_version" ).asText( null ) ),
					file.path( "sha" ).asText( null ) );
		} while( false );
		return result;
	}

	/**
	 * Edad del aviso: la fecha de su ultimo commit contra la hora que manda GitHub
	 * en la misma respuesta, para que un reloj mal puesto no abra ni cierre nada.
	 * Negativo si no se sabe, y entonces cuenta como caducado.
	 */
	private static long secondsSinceLastWrite( String repoFullName, String token ) throws Exception
	{
		long result = -1;
		do
		{
			String url = repoUrl( repoFullName ) + "/commits?path=" + LOCK_FILE_PATH + "&sha=" + LOCK_BRANCH + "&per_page=1";
			HttpResponse<String> response = send( GitUtils.authenticatedRequest( url, token ).GET().build() );
			// No saber cuando se escribio no es «hace mucho»: seria abrirlo dos veces
			if( response.statusCode() != 200 )
				throw new IllegalStateException( "Old host lock age failed: HTTP " + response.statusCode() );
			String written = GitUtils.JSON_MAPPER.readTree( response.body() )
					.path( 0 ).path( "commit" ).path( "committer" ).path( "date" ).asText( null );
			if( written == null )
				break;
			Instant now = response.headers().firstValue( "Date" )
					.map( date -> ZonedDateTime.parse( date, DateTimeFormatter.RFC_1123_DATE_TIME ).toInstant() )
					.orElse( Instant.now() );
			result = Math.max( 0, Duration.between( Instant.parse( written ), now ).getSeconds() );
		} while( false );
		return result;
	}

	// ---- FASE 3 — Escritura --------------------------------------------------

	/**
	 * Deja o renueva el aviso a nuestro nombre.
	 *
	 * @return false si no se ha podido, tambien porque una version vieja se ha adelantado
	 */
	static boolean hold( String repoFullName, String token, String nickname, HostLock.HostDetails details ) throws Exception
	{
		boolean result = false;
		do
		{
			Held current = read( repoFullName, token );
			if( current.blocks( nickname ) || !ensureBranch( repoFullName, token ) )
				break;

			ObjectNode lease = GitUtils.JSON_MAPPER.createObjectNode()
					.put( "host_nickname", nickname )
					.put( "machine", System.getProperty( "user.name", "unknown" ) )
					.put( "started_at", Instant.now().toString() )
					.put( "lease_seconds", LEASE_SECONDS )
					.put( WRITTEN_BY, app.UpdateChecker.currentVersion() );
			if( details.tunnelAddress() != null && !details.tunnelAddress().isBlank() )
				lease.put( "tunnel_address", details.tunnelAddress() );
			if( details.minecraftVersion() != null && !details.minecraftVersion().isBlank() )
				lease.put( "minecraft_version", details.minecraftVersion() );

			ObjectNode body = GitUtils.JSON_MAPPER.createObjectNode()
					.put( "message", "Host lock held by " + nickname )
					.put( "content", Base64.getEncoder().encodeToString( lease.toString().getBytes( StandardCharsets.UTF_8 ) ) )
					.put( "branch", LOCK_BRANCH );
			if( current.contentSha() != null )
				body.put( "sha", current.contentSha() );
			int statusCode = send( GitUtils.authenticatedRequest( contentsUrl( repoFullName ), token )
					.PUT( HttpRequest.BodyPublishers.ofString( body.toString() ) )
					.header( "Content-Type", "application/json" ).build() ).statusCode();
			result = statusCode == 200 || statusCode == 201;
		} while( false );
		return result;
	}

	/**
	 * Lo quita si es nuestro: las versiones viejas entienden que esta libre cuando
	 * el fichero no esta. Se repite si entre medias entro una renovacion que ya iba
	 * de camino: dejaria el mundo cerrado para ellas durante horas.
	 */
	static void release( String repoFullName, String token, String nickname ) throws Exception
	{
		int statusCode = 409;
		for( int attempt = 0; attempt < 3 && statusCode == 409; attempt++ )
		{
			Held current = read( repoFullName, token );
			if( current.host() == null || !current.host().equalsIgnoreCase( nickname ) )
				break;
			ObjectNode body = GitUtils.JSON_MAPPER.createObjectNode()
					.put( "message", "Host lock released by " + nickname )
					.put( "sha", current.contentSha() )
					.put( "branch", LOCK_BRANCH );
			statusCode = send( GitUtils.authenticatedRequest( contentsUrl( repoFullName ), token )
					.method( "DELETE", HttpRequest.BodyPublishers.ofString( body.toString() ) )
					.header( "Content-Type", "application/json" ).build() ).statusCode();
		}
	}

	/** La rama nace de la principal la primera vez; despues ya esta. */
	private static boolean ensureBranch( String repoFullName, String token ) throws Exception
	{
		boolean result = false;
		do
		{
			String refs = repoUrl( repoFullName ) + "/git/ref/heads/";
			int existing = send( GitUtils.authenticatedRequest( refs + LOCK_BRANCH, token ).GET().build() ).statusCode();
			if( existing == 200 )
			{
				result = true;
				break;
			}
			if( existing != 404 )
				break;

			HttpResponse<String> repository = send( GitUtils.authenticatedRequest( repoUrl( repoFullName ), token ).GET().build() );
			String mainBranch = repository.statusCode() == 200
					? GitUtils.JSON_MAPPER.readTree( repository.body() ).path( "default_branch" ).asText( null )
					: null;
			if( mainBranch == null )
				break;
			HttpResponse<String> tip = send( GitUtils.authenticatedRequest(
					refs + GitUtils.encodePathSegment( mainBranch ), token ).GET().build() );
			String tipSha = tip.statusCode() == 200
					? GitUtils.JSON_MAPPER.readTree( tip.body() ).path( "object" ).path( "sha" ).asText( null )
					: null;
			if( tipSha == null )
				break;

			ObjectNode body = GitUtils.JSON_MAPPER.createObjectNode()
					.put( "ref", "refs/heads/" + LOCK_BRANCH )
					.put( "sha", tipSha );
			int created = send( GitUtils.authenticatedRequest( repoUrl( repoFullName ) + "/git/refs", token )
					.POST( HttpRequest.BodyPublishers.ofString( body.toString() ) )
					.header( "Content-Type", "application/json" ).build() ).statusCode();
			// 422: otro la acaba de crear, que es lo que se queria
			result = created == 201 || created == 422;
		} while( false );
		return result;
	}

	private static HttpResponse<String> send( HttpRequest request ) throws Exception
	{
		return GitUtils.HTTP_CLIENT.send( request, HttpResponse.BodyHandlers.ofString() );
	}

	private static String repoUrl( String repoFullName )
	{
		return GitUtils.githubApiBase() + "/repos/" + HostLock.encodedRepo( repoFullName );
	}

	private static String contentsUrl( String repoFullName )
	{
		return repoUrl( repoFullName ) + "/contents/" + LOCK_FILE_PATH;
	}
}
