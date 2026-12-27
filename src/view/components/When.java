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

	/** Tiempo en marcha: «1 h 24 min», que se lee de un vistazo y no baila cada segundo. */
	public static String lasting( Duration elapsed )
	{
		long hours = elapsed.toHours();
		String minutes = elapsed.toMinutesPart() + " min";
		return hours == 0 ? minutes : hours + " h " + minutes;
	}
}
