package view;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import java.util.List;

class OperatorsTest
{
	@Test
	void namesAreReadHoweverTheyAreWritten()
	{
		assertEquals( List.of( "Alex", "Alexander", "Steve" ), GeneralConfigurationsWindows.names( " Alex,Alexander , Steve, ,Alex," ) );
		// Una lista vacia no es un operador sin nombre: se mandaba «/op » al servidor
		assertEquals( List.of(), GeneralConfigurationsWindows.names( "" ) );
		assertEquals( List.of(), GeneralConfigurationsWindows.names( null ) );
	}
}
