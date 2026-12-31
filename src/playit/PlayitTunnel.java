package playit;

import static app.Texts.tr;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.security.SecureRandom;
import java.util.HashSet;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

import gg.playit.api.ApiClient;
import gg.playit.api.ApiClientException;
import gg.playit.api.model.ApiSuccess;
import gg.playit.api.model.ApiSuccessNoFail;
import gg.playit.api.model.enums.ClaimAgentType;
import gg.playit.api.model.enums.ClaimSetupResponse;
import gg.playit.api.model.enums.PlayitNetwork;
import gg.playit.api.model.enums.TunnelType;
import gg.playit.api.model.request.AccountTunnelOriginCreate;
import gg.playit.api.model.request.AgentOrigin;
import gg.playit.api.model.request.AgentVersion;
import gg.playit.api.model.request.CreateTunnelEndpoint;
import gg.playit.api.model.request.ReqClaimExchange;
import gg.playit.api.model.request.ReqClaimSetup;
import gg.playit.api.model.request.ReqTunnelsCreateV1;
import gg.playit.api.model.request.TunnelProtocol;
import gg.playit.api.model.request.UseAllocRegion;
import gg.playit.api.model.response.AccountTunnelV1;
import gg.playit.api.model.response.AccountTunnelsV1;
import gg.playit.api.model.response.AgentRunDataV1;
import gg.playit.api.model.response.AgentSecretKey;
import gg.playit.api.model.response.AgentTunnelConfig;
import gg.playit.api.model.response.ConnectAddress;
import gg.playit.control.PlayitControlChannel;
import gg.playit.messages.ControlFeedReader;

/**
 * Optional public URL for the hosted server through playit.gg, fully managed
 * by the app: one-time browser claim, tunnel reuse by fixed address, and a
 * control-channel worker whose lifecycle follows the Minecraft server.
 * Modeled on the official plugin's PlayitManager, minus every Bukkit tie.
 */
public final class PlayitTunnel
{

	/**
	 * Minecraft-plugin platform id with a bumped version: playit rejects tunnel
	 * creation from agents that report the plugin's original 0.2.0
	 * (AgentVersionTooOld), verified against their live API on 2026-08-20.
	 */
	private static final AgentVersion AGENT_VERSION = new AgentVersion( "f4e73f52-f35c-4f18-9ab2-3aaa5c4488c1", 0, 16, 0 );
	private static final String AGENT_VERSION_STRING = "0.16.0";

	public enum Phase
	{
		OFF, CONNECTING, ONLINE, ERROR, INVALID_AUTH
	}

	public record ClaimOutcome( String secretKey, String error )
	{
		public boolean ok()
		{
			return secretKey != null;
		}
	}

	private final String secretKey;
	private final int minecraftPort;
	private final Consumer<String> activity;

	private volatile Phase phase = Phase.OFF;
	private volatile String publicAddress;
	private volatile boolean running;
	private Thread worker;
	private Thread watcher;

	/** Abre el canal con playit; en las pruebas, uno que se corta cuando se le pide. */
	interface Opener
	{
		PlayitControlChannel open() throws IOException;
	}

	private final Opener opener;
	private final Predicate<String> answers;
	/** Si por dentro tampoco contesta ( aun carga, o no enseña su estado ), la culpa no es del tunel. */
	private final BooleanSupplier isWorldAnswering;
	/** Todos los del mundo comparten la clave: si otro lo ha cogido, la direccion ahora es suya. */
	private final BooleanSupplier isTakenByOther;
	private volatile String reconnectReason;
	private String loggedReason;
	private static final String TAKEN  = "El mundo esta ahora a nombre de otro: no se le quita la direccion";
	static volatile long takenMillis   = 30_000;

	/** Una llamada de prueba cada minuto; con problemas, mas seguido. */
	static volatile long checkMillis       = 60_000;
	static volatile long troubledMillis    = 10_000;
	static volatile long retryMillis       = 5_000;
	/** Reconectar tarda unos segundos: antes de este rato no se molesta a nadie. */
	static volatile long noticeAfterMillis = 60_000;
	/** Recien abierto, playit tarda en empezar a mandar gente: colgarle entonces seria no acabar nunca. */
	static volatile long settleMillis      = 30_000;
	private volatile long openedNanos;

	private final Object connectionsSync = new Object();
	private final Set<String> activeConnections = new HashSet<>();

	/** @param isTakenByOther si el mundo esta ahora a nombre de otro; solo se pregunta al volver de un corte */
	public PlayitTunnel( String secretKey, int minecraftPort, Consumer<String> activity, BooleanSupplier isTakenByOther )
	{
		this( secretKey, minecraftPort, activity, () -> PlayitControlChannel.setup( secretKey, AGENT_VERSION ),
				address -> app.ServerPing.ping( address ).reachable(),
				() -> app.ServerPing.ping( "127.0.0.1:" + minecraftPort ).reachable(), isTakenByOther );
	}

	PlayitTunnel( String secretKey, int minecraftPort, Consumer<String> activity, Opener opener, Predicate<String> answers,
			BooleanSupplier isWorldAnswering, BooleanSupplier isTakenByOther )
	{
		this.opener  = opener;
		this.answers = answers;
		this.isWorldAnswering = isWorldAnswering;
		this.isTakenByOther   = isTakenByOther;
		this.secretKey = secretKey;
		this.minecraftPort = minecraftPort;
		this.activity = activity == null ? message ->
		{
		} : activity;
	}

	public Phase phase()
	{
		return phase;
	}
	public String publicAddress()
	{
		return publicAddress;
	}

	// ---- FASE 1 — Claim del agente contra playit.gg ------------------------

	public static String claimUrl( String claimCode )
	{
		return "https://playit.gg/claim/" + claimCode;
	}

	public static String newClaimCode()
	{
		byte[] random = new byte[8];
		new SecureRandom().nextBytes( random );
		StringBuilder hex = new StringBuilder( 16 );
		for( byte randomByte : random )
			hex.append( String.format( "%02x", randomByte ) );
		return hex.toString();
	}

	/**
	 * Blocking one-time claim: polls until the user approves the claim code in
	 * the browser (account or guest), then exchanges it for the agent secret.
	 * Run it from a background thread, never from the EDT.
	 */
	public static ClaimOutcome claimAgent( String claimCode, long timeoutSeconds )
	{
		ApiClient openClient = new ApiClient( null );
		long deadline = System.currentTimeMillis() + timeoutSeconds * 1000;

		while( System.currentTimeMillis() < deadline )
		{
			try
			{
				var setupResult = openClient.claimSetup(
						new ReqClaimSetup( claimCode, ClaimAgentType.SelfManaged, AGENT_VERSION_STRING ) );
				if( setupResult instanceof ApiSuccess<ClaimSetupResponse, ?> success )
				{
					switch( success.data() )
					{
						case UserAccepted ->
						{
							var exchange = openClient.claimExchange( new ReqClaimExchange( claimCode ) );
							if( exchange instanceof ApiSuccess<AgentSecretKey, ?> secret )
							{
								// El canje puede devolver una clave aun no activa: verificarla
								// contra la API antes de darla por buena (igual que el plugin oficial)
								if( waitUntilSecretWorks( secret.data().secret_key(), 30 ) )
								{
									return new ClaimOutcome( secret.data().secret_key(), null );
								}
								return new ClaimOutcome( null,
										"playit issued a key that never became valid; retry the authorization" );
							}
							return new ClaimOutcome( null, "playit claim exchange failed: " + exchange );
						}
						case UserRejected ->
						{
							return new ClaimOutcome( null, tr( "it was rejected" ) );
						}
						default ->
						{
							/* WaitingForUserVisit / WaitingForUser: seguir sondeando */ }
					}
				}
			}
			catch( ApiClientException transientFailure )
			{
				// Red inestable durante el sondeo: se reintenta hasta el deadline
			}

			try
			{
				Thread.sleep( 3000 );
			}
			catch( InterruptedException interrupted )
			{
				Thread.currentThread().interrupt();
				return new ClaimOutcome( null, tr( "the wait was interrupted" ) );
			}
		}
		return new ClaimOutcome( null, tr( "nobody approved it in time" ) );
	}

	/** True when the secret authenticates against the playit API. */
	public static boolean secretWorks( String secretKey )
	{
		try
		{
			return new ApiClient( secretKey ).v1AgentsRundata() instanceof ApiSuccessNoFail<AgentRunDataV1>;
		}
		catch( ApiClientException failure )
		{
			return false;
		}
	}

	private static boolean waitUntilSecretWorks( String secretKey, long timeoutSeconds )
	{
		long deadline = System.currentTimeMillis() + timeoutSeconds * 1000;
		while( System.currentTimeMillis() < deadline )
		{
			if( secretWorks( secretKey ) )
				return true;
			try
			{
				Thread.sleep( 2000 );
			}
			catch( InterruptedException interrupted )
			{
				Thread.currentThread().interrupt();
				return false;
			}
		}
		return false;
	}

	// ---- FASE 2 — Alta y descubrimiento del tunel --------------------------

	/** Finds the existing Minecraft Java tunnel or creates one; returns its fixed address. */
	public static String ensureTunnel( String secretKey ) throws IOException
	{
		ApiClient api = new ApiClient( secretKey );

		String agentId;
		try
		{
			var rundata = api.v1AgentsRundata();
			if( !(rundata instanceof ApiSuccessNoFail<AgentRunDataV1> success) )
			{
				throw new IOException( "playit agent rundata failed: " + rundata );
			}
			agentId = success.data().agent_id();
		}
		catch( ApiClientException failure )
		{
			if( failure.getStatusCode() == 401 || failure.getStatusCode() == 400 )
			{
				throw new IOException( "invalid authentication: playit rejected the stored secret", failure );
			}
			throw new IOException( "playit API unavailable: " + failure.getMessage(), failure );
		}

		try
		{
			String existing = findMinecraftTunnelAddress( api );
			if( existing != null )
				return existing;

			api.v1TunnelsCreate( new ReqTunnelsCreateV1(
					"Endershare",
					new TunnelProtocol.TunnelTypeDetail( TunnelType.MinecraftJava ),
					new AccountTunnelOriginCreate.Agent( new AgentOrigin( agentId, new AgentTunnelConfig() ) ),
					new CreateTunnelEndpoint.Region( new UseAllocRegion( PlayitNetwork.Global, null ) ),
					true,
					null ) );

			for( int attempt = 0; attempt < 10; attempt++ )
			{
				Thread.sleep( 1000 );
				String created = findMinecraftTunnelAddress( api );
				if( created != null )
					return created;
			}
		}
		catch( ApiClientException failure )
		{
			throw new IOException( "playit tunnel setup failed: " + failure.getMessage(), failure );
		}
		catch( InterruptedException interrupted )
		{
			Thread.currentThread().interrupt();
			throw new IOException( "interrupted while waiting for the playit tunnel", interrupted );
		}
		throw new IOException( "playit did not allocate a tunnel address in time" );
	}

	private static String findMinecraftTunnelAddress( ApiClient api ) throws ApiClientException
	{
		var tunnelsResult = api.v1TunnelsList();
		if( !(tunnelsResult instanceof ApiSuccessNoFail<AccountTunnelsV1> success) )
			return null;
		if( success.data().tunnels() == null )
			return null;
		for( AccountTunnelV1 tunnel : success.data().tunnels() )
		{
			if( tunnel.tunnel_type() != TunnelType.MinecraftJava )
				continue;
			String address = displayAddress( tunnel );
			if( address != null )
				return address;
		}
		return null;
	}

	private static String displayAddress( AccountTunnelV1 tunnel )
	{
		var addresses = tunnel.connect_addresses();
		if( addresses == null || addresses.isEmpty() )
			return null;
		var first = addresses.get( 0 );
		if( first instanceof ConnectAddress.Ip4 ip4 )
			return ip4.value().address() + ":" + ip4.value().default_port();
		if( first instanceof ConnectAddress.Ip6 ip6 )
			return ip6.value().address() + ":" + ip6.value().default_port();
		if( first instanceof ConnectAddress.Addr4 addr4 )
			return addr4.value().address();
		if( first instanceof ConnectAddress.Addr6 addr6 )
			return addr6.value().address();
		if( first instanceof ConnectAddress.Auto auto )
			return auto.value().address();
		if( first instanceof ConnectAddress.Domain domain )
			return domain.value().address();
		return null;
	}

	// ---- FASE 3 — Ciclo de vida del worker del canal de control ------------

	/** Starts the control-channel worker; returns immediately. */
	public synchronized void start()
	{
		if( running )
			return;
		running = true;
		phase = Phase.CONNECTING;
		worker = new Thread( this::runWorker, "endershare-playit-tunnel" );
		worker.setDaemon( true );
		worker.start();
		watcher = new Thread( this::watchFromOutside, "endershare-playit-check" );
		watcher.setDaemon( true );
		watcher.start();
	}

	/** Cuelga y vuelve a llamar. La direccion no cambia. */
	public void reconnect( String reason )
	{
		reconnectReason = reason;
	}

	/** Stops the worker and waits briefly for the control channel to close. */
	public synchronized void stop()
	{
		running = false;
		phase = Phase.OFF;
		if( worker != null )
		{
			worker.interrupt();
			try
			{
				worker.join( 5000 );
			}
			catch( InterruptedException interrupted )
			{
				Thread.currentThread().interrupt();
			}
			worker = null;
		}
		if( watcher != null )
		{
			watcher.interrupt();
			watcher = null;
		}
		app.WorldHealth.current().settle( app.WorldHealth.Kind.NOT_REACHABLE );
	}

	/**
	 * Llama a la direccion publica como lo haria un amigo. Es la unica prueba que
	 * vale: por dentro el mundo contesta siempre, y el tunel puede darse por bueno
	 * estando mudo. Ademas, el Endershare de los demas da un mundo por abandonado
	 * si no contesta en diez minutos, y deja abrir otra copia.
	 *
	 * Pipeline: esperar → llamar → contesta: quitar el aviso
	 *                            → no contesta dos veces: reconectar → sigue sin contestar: avisar
	 */
	private void watchFromOutside()
	{
		app.WorldHealth health = app.WorldHealth.current();
		long silentSince = 0;
		int failed       = 0;
		int calls        = 0;
		try
		{
			while( running )
			{
				Thread.sleep( failed > 0 || publicAddress == null ? troubledMillis : checkMillis );
				String address = publicAddress;
				if( address == null )
				{
					// Playit no dio la direccion al abrir: el canal nuevo la vuelve a pedir
					if( phase == Phase.ONLINE )
						reconnect( "falta la direccion" );
					continue;
				}
				boolean isAnswering = answers.test( address );
				// Parar el mundo mientras se llama no es un fallo
				if( !running )
					break;
				if( isAnswering )
				{
					if( failed >= 2 )
					{
						app.Log.event( "PUBLIC_ADDRESS", "Vuelve a contestar tras " + (System.nanoTime() - silentSince) / 1_000_000_000L + " s" );
						activity.accept( tr( "The public address works again" ) );
					}
					failed = 0;
					calls  = 0;
					health.settle( app.WorldHealth.Kind.NOT_REACHABLE );
					continue;
				}
				if( !isWorldAnswering.getAsBoolean() )
				{
					failed = 0;
					continue;
				}
				failed++;
				if( failed == 1 )
					silentSince = System.nanoTime();
				// Una llamada perdida le pasa a cualquiera; dos seguidas ya no
				// Y si colgar no lo arregla, cada vez se espera el doble, hasta ocho minutos: hay
				// redes desde las que uno no llega a su propia direccion
				boolean isSettled = phase == Phase.ONLINE && System.nanoTime() - openedNanos >= (settleMillis << Math.min( calls, 4 )) * 1_000_000L;
				if( failed >= 2 && isSettled )
				{
					calls++;
					app.Log.event( "PUBLIC_ADDRESS", "No contesta desde fuera ( " + failed + " veces ): se reconecta" );
					reconnect( "la direccion no contesta desde fuera" );
				}
				if( failed >= 2 && System.nanoTime() - silentSince >= noticeAfterMillis * 1_000_000L )
					health.raise( app.WorldHealth.Kind.NOT_REACHABLE, app.WorldHealth.Severity.WARNING, app.WorldHealth.Remedy.RECONNECT,
							() -> tr( "Nobody can join from outside: the public address is not answering. It keeps trying by itself." ) );
				// stop() pudo quitar el aviso justo antes de ponerlo
				if( !running )
					health.settle( app.WorldHealth.Kind.NOT_REACHABLE );
			}
		}
		catch( InterruptedException stopped )
		{
			Thread.currentThread().interrupt();
		}
	}

	private void runWorker()
	{
		try
		{
			publicAddress = ensureTunnel( secretKey );
			activity.accept( tr( "Public address ready: {0}", publicAddress ) );
		}
		catch( IOException | RuntimeException failure )
		{
			phase = failure.getMessage() != null && failure.getMessage().contains( "invalid authentication" )
					? Phase.INVALID_AUTH
					: Phase.ERROR;
			activity.accept( tr( "The public address does not work: {0}", failure.getMessage() ) );
			if( phase == Phase.INVALID_AUTH )
				return;
		}

		boolean isFirst = true;
		while( running )
		{
			try
			{
				// Tras un corte largo otro ha podido abrir el mundo: pelearse por la direccion
				// echaria a la gente de los dos cada pocos segundos
				if( !isFirst && isTakenByOther.getAsBoolean() )
				{
					phase = Phase.ERROR;
					if( !TAKEN.equals( loggedReason ) )
						app.Log.event( "PUBLIC_ADDRESS", TAKEN );
					loggedReason = TAKEN;
					Thread.sleep( takenMillis );
					continue;
				}
			}
			catch( InterruptedException stopped )
			{
				Thread.currentThread().interrupt();
				return;
			}
			isFirst = false;
			try (PlayitControlChannel channel = opener.open())
			{
				phase       = Phase.ONLINE;
				openedNanos = System.nanoTime();
				reconnectReason = null;
				if( loggedReason != null )
					app.Log.event( "PUBLIC_ADDRESS", "Canal con playit abierto otra vez" );
				loggedReason = null;

				// Registrar el canal actualiza la version del agente en playit;
				// reintentar aqui cura el AgentVersionTooOld de un fallo previo
				if( publicAddress == null )
				{
					try
					{
						publicAddress = ensureTunnel( secretKey );
						activity.accept( tr( "Public address ready: {0}", publicAddress ) );
					}
					catch( IOException | RuntimeException stillFailing )
					{
						activity.accept( tr( "The public address does not work: {0}", stillFailing.getMessage() ) );
					}
				}

				while( running )
				{
					var message = channel.update();
					// Sin esto, un corte de red dejaba el bucle esperando para siempre
					String lost = reconnectReason != null ? reconnectReason : channel.whyLost();
					if( lost != null )
						throw new IOException( lost );
					if( message.isEmpty() )
						continue;

					if( message.get() instanceof ControlFeedReader.NewClient newClient )
					{
						// playit reenvia el mismo NewClient varias veces: la clave par
						// origen-destino evita abrir dos puentes para un solo jugador
						String connectionKey = newClient.peerAddr + "-" + newClient.connectAddr;
						boolean firstNotice;
						synchronized( connectionsSync )
						{
							firstNotice = activeConnections.add( connectionKey );
						}
						if( firstNotice )
						{
							InetSocketAddress claimAddress = new InetSocketAddress(
									InetAddress.getByAddress( newClient.claimAddress.ipBytes ),
									Short.toUnsignedInt( newClient.claimAddress.portNumber ) );
							TcpBridge.open( claimAddress, newClient.claimToken, minecraftPort, () ->
							{
								synchronized( connectionsSync )
								{
									activeConnections.remove( connectionKey );
								}
							} );
						}
					}
				}
			}
			// Tambien lo inesperado: un mensaje raro de playit mataba este hilo, y la
			// direccion se quedaba muda sin que nadie lo supiera
			catch( IOException | RuntimeException failure )
			{
				if( !running )
					break;
				// Sin internet se intenta cada pocos segundos: se apunta una vez por motivo
				String reason = reasonOf( failure );
				if( !reason.equals( loggedReason ) )
					app.Log.event( "PUBLIC_ADDRESS", "Se cae el canal con playit y se vuelve a abrir: " + reason );
				loggedReason = reason;
				if( failure.getMessage() != null && failure.getMessage().contains( "invalid authentication" ) )
				{
					phase = Phase.INVALID_AUTH;
					activity.accept( tr( "playit.gg no longer accepts the saved key. Turn the public address off and on in Settings" ) );
					return;
				}
				phase = Phase.ERROR;
				try
				{
					Thread.sleep( retryMillis );
				}
				catch( InterruptedException interrupted )
				{
					Thread.currentThread().interrupt();
					return;
				}
				phase = Phase.CONNECTING;
			}
		}
		phase = Phase.OFF;
	}

	private static String reasonOf( Exception failure )
	{
		Throwable cause = failure.getCause() == null ? failure : failure.getCause();
		return cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
	}
}
