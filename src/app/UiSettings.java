package app;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Properties;

/**
 * Preferencias de aspecto de ESTA persona en ESTE ordenador: idioma y tema. Se
 * guardan en el data dir y no en la carpeta del mundo, que viaja a los demas.
 *
 * <p>Sin eleccion guardada se sigue al sistema: quien nunca abre Preferencias
 * ve la aplicacion en el idioma y el tema de su ordenador.</p>
 */
public final class UiSettings
{
	public enum Language
	{
		SPANISH( "es" ), ENGLISH( "en" );

		private final String code;

		Language( String code )
		{
			this.code = code;
		}

		public String code()
		{
			return code;
		}
	}

	public enum Theme
	{
		SYSTEM, LIGHT, DARK
	}

	/** Las pruebas fijan el idioma por aqui: no pueden depender del ordenador que las corre. */
	private static final String LANGUAGE_PROPERTY = "endershare.language";
	private static final String SETTINGS_FILE     = "ui.properties";
	private static final String LANGUAGE_KEY      = "language";
	private static final String THEME_KEY         = "theme";

	private static volatile Language chosenLanguage = null;

	private UiSettings()
	{
	}

	public static Language language()
	{
		Language result = chosenLanguage;
		if( result == null )
		{
			String code = System.getProperty( LANGUAGE_PROPERTY );
			if( code == null )
				code = load().getProperty( LANGUAGE_KEY );
			if( code == null )
				code = Locale.getDefault().getLanguage();
			result = "es".equalsIgnoreCase( code ) ? Language.SPANISH : Language.ENGLISH;
			chosenLanguage = result;
		}
		return result;
	}

	public static void setLanguage( Language language )
	{
		chosenLanguage = language;
		store( LANGUAGE_KEY, language.code() );
	}

	public static Theme theme()
	{
		Theme result = Theme.SYSTEM;
		String saved = load().getProperty( THEME_KEY, "" );
		for( Theme candidate : Theme.values() )
		{
			if( candidate.name().equalsIgnoreCase( saved ) )
				result = candidate;
		}
		return result;
	}

	public static void setTheme( Theme theme )
	{
		store( THEME_KEY, theme.name().toLowerCase( Locale.ROOT ) );
	}

	private static Properties load()
	{
		Properties properties = new Properties();
		Path file = AppPaths.dataFile( SETTINGS_FILE );
		if( Files.isRegularFile( file ) )
		{
			try (InputStream input = Files.newInputStream( file ))
			{
				properties.load( input );
			}
			catch( IOException | IllegalArgumentException unreadable )
			{
				// Ilegible = como si no hubiera eleccion: se sigue al sistema
				Log.event( "UI", "Las preferencias de aspecto no pudieron leerse", unreadable );
			}
		}
		return properties;
	}

	private static void store( String key, String value )
	{
		Properties properties = load();
		properties.setProperty( key, value );
		Path file = AppPaths.dataFile( SETTINGS_FILE );
		try
		{
			Files.createDirectories( file.getParent() );
			try (OutputStream output = Files.newOutputStream( file ))
			{
				properties.store( output, "Endershare look and language" );
			}
		}
		catch( IOException writeFailure )
		{
			// La eleccion vale para esta sesion aunque no se pueda guardar
			Log.event( "UI", "Las preferencias de aspecto no pudieron guardarse", writeFailure );
		}
	}
}
