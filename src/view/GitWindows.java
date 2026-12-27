package view;

import static app.Texts.tr;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import javax.swing.JPasswordField;
import javax.swing.JTextField;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jgit.GitUtils;
import jgit.TokenStore;
import minecraftServerManagement.ForgeUtils;
import view.components.Dialogs;
import view.components.FormWindow;

/**
 * Ventanas de la integracion con GitHub: entrar e invitar. La sesion se valida
 * SIEMPRE contra la API antes de guardarla y el token nunca se vuelve a mostrar.
 * Las invitaciones y los mundos por descargar no tienen ventana: salen solos en
 * la lista de mundos.
 */
public final class GitWindows
{

	/** La pagina de GitHub ya rellena: solo queda pulsar «Generate token». */
	private static final String NEW_TOKEN_URL = "https://github.com/settings/tokens/new?scopes=repo&description=Endershare";
	private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds( 20 );
	private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder().connectTimeout( REQUEST_TIMEOUT ).build();
	private static final ObjectMapper JSON_MAPPER = new ObjectMapper();

	private GitWindows()
	{
	}

	// ---- FASE 1 — Entrar ----------------------------------------------------

	/**
	 * Se piden el token y el correo, no el usuario: el token ya dice de quien es, y
	 * preguntarlo solo servia para que alguien lo escribiera mal.
	 */
	public static void signIntoGitHubWnd( Runnable doAfterSignIn )
	{
		JPasswordField tokenInput = new JPasswordField();
		JTextField emailInput = new JTextField();
		tokenInput.putClientProperty( "JTextField.placeholderText", "ghp_…" );
		tokenInput.putClientProperty( "FlatLaf.style", "showRevealButton: true" );

		FormWindow form = new FormWindow( tr( "Sign in to GitHub" ),
				tr( "Your worlds are kept in private repositories of your account. GitHub gives you a key for Endershare: create it, copy it and paste it here." ),
				tr( "Sign in" ) );
		form.field( tr( "Key" ), tokenInput, null );
		form.field( tr( "Email of your account" ), emailInput, null );
		form.extra( tr( "Create the key" ), () -> ForgeUtils.openURL( NEW_TOKEN_URL ) );
		form.onAction( () -> signIn( new String( tokenInput.getPassword() ).trim(), emailInput.getText().trim() ), doAfterSignIn );
		form.open();
	}

	/** Motivo por el que no se puede entrar, o null con la sesion ya guardada. */
	private static String signIn( String token, String email )
	{
		if( token.isEmpty() )
			return tr( "Paste the key." );
		if( !email.matches( "[^\\s@]+@[^\\s@]+\\.[^\\s@]+" ) )
			return tr( "Write a valid email." );
		String login = getAuthenticatedLogin( token );
		if( login == null )
			return tr( "GitHub does not accept that key. It may have expired, or there is no connection." );
		if( !TokenStore.saveUserData( login, email, token ) )
			return tr( "The session could not be saved. Check the permissions of {0}", app.AppPaths.data() );
		return null;
	}

	// ---- FASE 2 — Invitar ---------------------------------------------------

	public static void addHostingUser()
	{
		JTextField nicknameInput = new JTextField();
		FormWindow form = new FormWindow( tr( "Invite someone to this world" ),
				tr( "GitHub sends them an email. They will be able to open the world on their computer." ), tr( "Invite" ) );
		form.field( tr( "Their GitHub user" ), nicknameInput, null );
		form.onAction( () -> invite( nicknameInput.getText().trim() ),
				() -> Dialogs.info( tr( "Invitation sent" ), tr( "{0} will see it in the list of worlds of Endershare.", nicknameInput.getText().trim() ) ) );
		form.open();
	}

	/** Motivo por el que no se ha podido invitar, o null si la invitacion ha salido. */
	private static String invite( String nickname ) throws Exception
	{
		if( nickname.isEmpty() )
			return tr( "Write their user." );
		if( nickname.equalsIgnoreCase( TokenStore.getSavedUserData().get( "nickname" ) ) )
			return tr( "That is you." );
		if( !checkNickname( nickname ) )
			return tr( "There is no user called {0} on GitHub.", nickname );
		// Antes, si GitHub decia que no, la ventana se cerraba igual y sin decir nada
		return GitUtils.inviteHostingUser( nickname ) ? null
				: tr( "GitHub did not send the invitation. Only the owner of the world can invite." );
	}

	// ---- FASE 3 — Validaciones contra la API de GitHub ----------------------

	/** Un nickname existe si GitHub devuelve 200 en su perfil publico. */
	private static boolean checkNickname( String nickname )
	{
		boolean result = false;
		do
		{
			String encodedNickname = URLEncoder.encode( nickname.trim(), StandardCharsets.UTF_8 );
			HttpRequest request = HttpRequest.newBuilder()
					.uri( URI.create( githubApiBase() + "/users/" + encodedNickname ) )
					.timeout( REQUEST_TIMEOUT )
					.header( "User-Agent", "Peer_To_Peer_Minecraft_Server_System/1.0" )
					.header( "Accept", "application/vnd.github+json" )
					.header( "X-GitHub-Api-Version", "2022-11-28" )
					.build();

			HttpResponse<Void> response;
			try
			{
				response = HTTP_CLIENT.send( request, HttpResponse.BodyHandlers.discarding() );
			}
			catch( Exception requestFailure )
			{
				// Sin red no se puede confirmar el nickname: se trata como inexistente
				// para no invitar a ciegas a alguien que quiza no existe
				app.Log.event( "GIT_AUTH_UI", "No se pudo comprobar el nickname en GitHub", requestFailure );
				break;
			}

			result = response.statusCode() == 200;
		} while( false );
		return result;
	}

	/**
	 * Login canonico del dueno del token, o null si el token no vale o GitHub no
	 * responde. Es la unica fuente fiable del nickname: lo que teclee el usuario
	 * solo sirve para avisarle de que se ha equivocado de cuenta.
	 */
	static String getAuthenticatedLogin( String token )
	{
		String result = null;
		do
		{
			HttpRequest request = HttpRequest.newBuilder()
					.uri( URI.create( githubApiBase() + "/user" ) )
					.GET()
					.timeout( REQUEST_TIMEOUT )
					.header( "Authorization", "Bearer " + token )
					.header( "User-Agent", "Peer_To_Peer_Minecraft_Server_System/1.0" )
					.header( "Accept", "application/vnd.github+json" )
					.header( "X-GitHub-Api-Version", "2022-11-28" )
					.build();

			HttpResponse<String> response;
			try
			{
				response = HTTP_CLIENT.send( request, HttpResponse.BodyHandlers.ofString() );
			}
			catch( Exception requestFailure )
			{
				app.Log.event( "GIT_AUTH_UI", "No se pudo validar el token contra GitHub", requestFailure );
				break;
			}

			// 401/403: token invalido, caducado o sin el scope necesario
			if( response.statusCode() != 200 )
				break;

			try
			{
				JsonNode body = JSON_MAPPER.readTree( response.body() );
				String login = body.path( "login" ).asText( null );
				result = login == null || login.isBlank() ? null : login;
			}
			catch( Exception malformedBody )
			{
				// Respuesta que no es el JSON esperado (proxy, portal cautivo...)
				app.Log.event( "GIT_AUTH_UI", "Respuesta de /user ilegible", malformedBody );
			}
		} while( false );
		return result;
	}

	/** La base se puede sobreescribir por system property para poder testear contra un servidor local. */
	private static String githubApiBase()
	{
		String base = System.getProperty( "endershare.githubApiBase", "https://api.github.com" );
		boolean endsWithSlash = base.endsWith( "/" );
		return endsWithSlash ? base.substring( 0, base.length() - 1 ) : base;
	}
}
