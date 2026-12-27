package view;

import static app.Texts.tr;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import javax.swing.JTextField;

import cloud.ZipUtils;
import minecraftServerManagement.ForgeUtils;
import view.components.FormWindow;

/**
 * Ventana de operadores. La lista se guarda en un fichero propio (no en el
 * ops.json de Minecraft) porque tiene que sobrevivir a los borrados y clonados
 * de la carpeta del servidor, y se sincroniza con el servidor vivo mandandole
 * /op y /deop de lo que ha cambiado.
 */
public final class GeneralConfigurationsWindows
{

	public static final Path USER_OPS_PATH = app.AppPaths.dataFile( "userOps.properties" );
	private static final String SERVER_OPS = "userOps";
	private static final String ENDERSHARE_OPS = "usersOpsForCustomCommands";

	private GeneralConfigurationsWindows()
	{
	}

	public static void generalConfigurations()
	{
		JTextField serverOperators = new JTextField( String.join( ", ", saved( SERVER_OPS ) ) );
		JTextField endershareOperators = new JTextField( String.join( ", ", saved( ENDERSHARE_OPS ) ) );
		FormWindow form = new FormWindow( tr( "Operators" ), tr( "Write the Minecraft names separated by commas." ), tr( "Save" ) );
		form.field( tr( "Minecraft commands" ), serverOperators, null );
		form.field( tr( "Endershare commands" ), endershareOperators, tr( "The ones that start with \\, like \\stop or \\restart." ) );
		form.onAction( () -> save( serverOperators.getText(), endershareOperators.getText() ), null );
		form.open();
	}

	/** Nombres de una lista escrita a mano: con comas, con espacios o con las dos cosas, y sin huecos. */
	public static List<String> names( String text )
	{
		List<String> result = new ArrayList<>();
		for( String name : (text == null ? "" : text).split( "[,\\s]+" ) )
		{
			if( !name.isBlank() && !result.contains( name ) )
				result.add( name );
		}
		return result;
	}

	private static List<String> saved( String list )
	{
		return ZipUtils.existsDirectory( USER_OPS_PATH ) ? names( ZipUtils.getDataFromPropertiesFile( list, USER_OPS_PATH ) ) : List.of();
	}

	private static String save( String serverText, String endershareText )
	{
		List<String> server = names( serverText );
		List<String> endershare = names( endershareText );
		for( List<String> list : List.of( server, endershare ) )
		{
			for( String name : list )
			{
				if( !name.matches( "[A-Za-z0-9_]{1,16}" ) )
					return tr( "{0} is not a Minecraft name.", name );
			}
		}

		List<String> previous = saved( SERVER_OPS );
		ZipUtils.createOrModiFyPropertiesFile( SERVER_OPS, String.join( ", ", server ), USER_OPS_PATH );
		ZipUtils.createOrModiFyPropertiesFile( ENDERSHARE_OPS, String.join( ", ", endershare ), USER_OPS_PATH );

		if( MainFrame.serverIsOn )
			applyToRunningServer( previous, server );
		else if( MainFrame.serverOpenedDirectory != null && !previous.equals( server ) )
			// Parado: se borra el ops.json para que Minecraft lo rehaga con la lista nueva
			ZipUtils.deleteDirectory( MainFrame.serverOpenedDirectory.toPath().resolve( "ops.json" ) );
		return null;
	}

	/**
	 * Con el servidor en marcha el ops.json ya esta en su memoria: solo valen los
	 * comandos. Se comparan nombres enteros: buscando trozos de texto, quitar a
	 * «Alex» no hacia nada si seguia «Alexander», y vaciar la lista no se lo
	 * quitaba a nadie.
	 */
	private static void applyToRunningServer( List<String> previous, List<String> current )
	{
		for( String removed : previous )
		{
			if( !current.contains( removed ) )
				ForgeUtils.sendCommand( "/deop " + removed, MainFrame.serverProcess, MainFrame.serverWriter );
		}
		for( String added : current )
		{
			if( !previous.contains( added ) )
				ForgeUtils.sendCommand( "/op " + added, MainFrame.serverProcess, MainFrame.serverWriter );
		}
	}
}
