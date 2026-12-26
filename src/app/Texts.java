package app;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.util.Map;

/**
 * Textos en los dos idiomas de la aplicacion. El ingles va escrito en el propio
 * codigo y hace de clave; el español sale de {@code /i18n/es.json}. Asi el
 * codigo se lee sin ir a buscar claves, y un texto que se olvide traducir sale
 * en ingles en vez de como un codigo. {@code TextsCatalogTest} recorre el codigo
 * y falla si a algun texto le falta su traduccion.
 */
public final class Texts
{
	private static final Map<String, String> SPANISH = loadSpanish();

	private Texts()
	{
	}

	/**
	 * Texto que se resuelve al pintarlo y no al crearlo: el estado del mundo se
	 * guarda durante horas, y si se cambia de idioma tiene que cambiar con el.
	 */
	public record Message( String english, Object... arguments )
	{
		@Override
		public String toString()
		{
			return tr( english, arguments );
		}
	}

	public static Message lazy( String english, Object... arguments )
	{
		return new Message( english, arguments );
	}

	/** El texto en el idioma elegido, con {0}, {1}… sustituidos por los argumentos. */
	public static String tr( String english, Object... arguments )
	{
		String result = english;
		if( UiSettings.language() == UiSettings.Language.SPANISH )
			result = SPANISH.getOrDefault( english, english );
		for( int index = 0; index < arguments.length; index++ )
			result = result.replace( "{" + index + "}", String.valueOf( arguments[index] ) );
		return result;
	}

	static Map<String, String> spanish()
	{
		return SPANISH;
	}

	private static Map<String, String> loadSpanish()
	{
		Map<String, String> result = Map.of();
		try (InputStream input = Texts.class.getResourceAsStream( "/i18n/es.json" ))
		{
			result = new ObjectMapper().readValue( input, new TypeReference<Map<String, String>>()
			{
			} );
		}
		catch( Exception missingCatalog )
		{
			// Sin catalogo la aplicacion sigue entera, en ingles
			Log.event( "UI", "No se pudo cargar el catalogo en español", missingCatalog );
		}
		return result;
	}
}
