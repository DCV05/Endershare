package app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Todo texto que se enseña esta en los dos idiomas, con los mismos huecos, y no sobra ninguno. */
class TextsCatalogTest
{
	private static final Pattern USE = Pattern.compile( "\\b(?:tr|lazy)\\(\\s*\"((?:[^\"\\\\]|\\\\.)*)\"" );
	private static final Pattern HOLE = Pattern.compile( "\\{\\d}" );

	@Test
	void everyTextHasItsSpanishAndNoneIsLeftOver() throws IOException
	{
		Set<String> used = textsInTheCode();
		assertTrue( used.size() > 300, "El recorrido del codigo no esta encontrando los textos" );
		Set<String> missing = new TreeSet<>( used );
		missing.removeAll( Texts.spanish().keySet() );
		assertEquals( Set.of(), missing, "Sin traducir en src/resources/i18n/es.json" );
		Set<String> unused = new TreeSet<>( Texts.spanish().keySet() );
		unused.removeAll( used );
		assertEquals( Set.of(), unused, "Traducciones que ya no usa nadie" );
	}

	@Test
	void translationsKeepTheirHoles()
	{
		Texts.spanish().forEach( ( english, spanish ) -> assertEquals( holes( english ), holes( spanish ), english ) );
	}

	private static Set<String> textsInTheCode() throws IOException
	{
		Set<String> result = new TreeSet<>();
		List<Path> sources;
		try (Stream<Path> tree = Files.walk( Path.of( "src" ) ))
		{
			sources = tree.filter( file -> file.toString().endsWith( ".java" ) && !file.endsWith( "Texts.java" ) ).toList();
		}
		for( Path source : sources )
		{
			Matcher matcher = USE.matcher( Files.readString( source ) );
			while( matcher.find() )
				result.add( matcher.group( 1 ).translateEscapes() );
		}
		return result;
	}

	private static Set<String> holes( String text )
	{
		Set<String> result = new TreeSet<>();
		Matcher matcher = HOLE.matcher( text );
		while( matcher.find() )
			result.add( matcher.group() );
		return result;
	}
}
