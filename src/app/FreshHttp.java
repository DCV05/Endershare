package app;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Peticiones que no se quedan pegadas a una conexión muerta.
 *
 * <p>El cliente de Java guarda la conexión y la reutiliza. Si la red se corta un
 * momento o el ordenador cambia de wifi a cable, esa conexión ya no lleva a
 * ninguna parte, pero no da error: cada petición espera hasta agotar su tiempo.
 * El 30-dic-2026 fueron once minutos sin saber nada de GitHub con internet
 * funcionando. Aquí, tras el primer fallo se tira y la siguiente abre una nueva.</p>
 */
public final class FreshHttp
{

	private final Duration connectTimeout;
	private volatile HttpClient client;

	public FreshHttp( Duration connectTimeout )
	{
		this.connectTimeout = connectTimeout;
		this.client         = open();
	}

	private HttpClient open()
	{
		return HttpClient.newBuilder().connectTimeout( connectTimeout ).build();
	}

	/** Igual que {@link HttpClient#send}; el fallo llega a quien llama, que ya sabe qué hacer con él. */
	public <T> HttpResponse<T> send( HttpRequest request, HttpResponse.BodyHandler<T> handler ) throws IOException, InterruptedException
	{
		HttpClient used = client;
		try
		{
			return used.send( request, handler );
		}
		catch( IOException noAnswer )
		{
			synchronized( this )
			{
				// Con varias peticiones a la vez fallan todas: solo la primera cambia de cliente
				if( client == used )
				{
					client = open();
					// Deja acabar lo que tuviera en marcha y suelta su hilo: sin internet se falla
					// cada pocos segundos, y eran miles hasta que Java hacia limpieza
					used.shutdown();
				}
			}
			throw noAnswer;
		}
	}
}
