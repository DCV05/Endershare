package view.components;

import static app.Texts.tr;

import app.UiSettings;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/** Fechas como las diria una persona: «hoy a las 23:14», «ayer», «24 dic». */
public final class When
{
	private When()
	{
	}

	public static String at( Instant moment )
	{
		return at( moment, LocalDateTime.now() );
	}

	static String at( Instant moment, LocalDateTime now )
	{
		if( moment == null )
			return "—";
		LocalDateTime local = LocalDateTime.ofInstant( moment, ZoneId.systemDefault() );
		LocalDate day = local.toLocalDate();
		String hour = local.format( DateTimeFormatter.ofPattern( "HH:mm" ) );
		if( day.equals( now.toLocalDate() ) )
			return tr( "today at {0}", hour );
		if( day.equals( now.toLocalDate().minusDays( 1 ) ) )
			return tr( "yesterday at {0}", hour );
		Locale locale = Locale.forLanguageTag( UiSettings.language().code() );
		String pattern = day.getYear() == now.getYear() ? "d MMM" : "d MMM yyyy";
		return local.format( DateTimeFormatter.ofPattern( pattern, locale ) );
	}

	/** Con la hora siempre, que en una lista de copias es lo que las distingue. */
	public static String exactly( Instant moment )
	{
		LocalDate day = LocalDateTime.ofInstant( moment, ZoneId.systemDefault() ).toLocalDate();
		return day.isBefore( LocalDate.now().minusDays( 1 ) ) ? tr( "{0} at {1}", at( moment ), hour( moment ) ) : at( moment );
	}

	/** Dentro de una frase, lo de hoy no necesita decir que es hoy: «desde las 21:02». */
	public static String since( Instant moment )
	{
		return isToday( moment ) ? tr( "since today at {0}", hour( moment ) ) : tr( "since {0}", at( moment ) );
	}

	/** «a las 21:14», para lo que va a pasar enseguida. */
	public static String soon( Instant moment )
	{
		return isToday( moment ) ? tr( "at {0}", hour( moment ) ) : at( moment );
	}

	private static boolean isToday( Instant moment )
	{
		return LocalDateTime.ofInstant( moment, ZoneId.systemDefault() ).toLocalDate().equals( LocalDate.now() );
	}

	private static String hour( Instant moment )
	{
		return LocalDateTime.ofInstant( moment, ZoneId.systemDefault() ).format( DateTimeFormatter.ofPattern( "HH:mm" ) );
	}

	/** Tiempo en marcha: «1 h 24 min», que se lee de un vistazo y no baila cada segundo. */
	public static String lasting( Duration elapsed )
	{
		long hours = elapsed.toHours();
		String minutes = elapsed.toMinutesPart() + " min";
		return hours == 0 ? minutes : hours + " h " + minutes;
	}
}
