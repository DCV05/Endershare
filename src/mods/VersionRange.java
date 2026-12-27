package mods;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lo que un mod de Fabric pide de otro: «>=2.0.4 <3.0.0», «0.13.x», «~1.19», «*».
 * Ante algo que no se entiende contesta que si: el cargador de Fabric tiene la
 * ultima palabra, y negar de mas dejaria sin poner un mod que funciona.
 */
final class VersionRange
{
	private static final Pattern TERM    = Pattern.compile( "\\s*(>=|<=|>|<|=|~|\\^)?\\s*([^\\s]+)" );
	private static final Pattern NUMBERS = Pattern.compile( "^v?(\\d+(?:\\.\\d+)*)(.*)$" );

	private VersionRange()
	{
	}

	/** Los terminos separados por espacios tienen que cumplirse todos. */
	static boolean accepts( String range, String version )
	{
		if( range == null || range.isBlank() || version == null )
			return true;
		Matcher terms = TERM.matcher( range.trim() );
		while( terms.find() )
		{
			if( !term( terms.group( 1 ) == null ? "=" : terms.group( 1 ), terms.group( 2 ), version ) )
				return false;
		}
		return true;
	}

	private static boolean term( String operator, String wanted, String version )
	{
		if( "*".equals( wanted ) )
			return true;
		// «0.13.x»: basta con que coincidan los numeros de delante de la x
		Matcher wildcard = Pattern.compile( "^((?:\\d+\\.)+)[xX*].*$" ).matcher( wanted );
		if( wildcard.matches() )
			return (version + ".").startsWith( wildcard.group( 1 ) );
		if( !NUMBERS.matcher( wanted ).matches() || !NUMBERS.matcher( version ).matches() )
			return true;
		int order = compare( version, wanted );
		return switch( operator )
		{
			case ">=" -> order >= 0;
			case "<=" -> order <= 0;
			case ">"  -> order > 0;
			case "<"  -> order < 0;
			case "~"  -> order >= 0 && number( version, 0 ) == number( wanted, 0 ) && number( version, 1 ) == number( wanted, 1 );
			case "^"  -> order >= 0 && number( version, 0 ) == number( wanted, 0 );
			default   -> order == 0;
		};
	}

	/** Por numeros, y a numeros iguales la beta («-alpha») va antes que la definitiva. */
	static int compare( String one, String other )
	{
		for( int index = 0; index < 5; index++ )
		{
			int order = Integer.compare( number( one, index ), number( other, index ) );
			if( order != 0 )
				return order;
		}
		return Boolean.compare( early( other ), early( one ) );
	}

	private static boolean early( String version )
	{
		Matcher parts = NUMBERS.matcher( version );
		return parts.matches() && parts.group( 2 ).startsWith( "-" );
	}

	private static int number( String version, int index )
	{
		Matcher parts = NUMBERS.matcher( version );
		if( !parts.matches() )
			return 0;
		String[] numbers = parts.group( 1 ).split( "\\." );
		try
		{
			return index < numbers.length ? Integer.parseInt( numbers[index] ) : 0;
		}
		catch( NumberFormatException tooLong )
		{
			return Integer.MAX_VALUE;
		}
	}
}
