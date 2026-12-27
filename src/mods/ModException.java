package mods;

import java.io.IOException;

/**
 * Un cambio que no se puede hacer, contado ya para la persona. Cualquier otro
 * {@link IOException} (red, disco, una respuesta rara) lleva un mensaje tecnico
 * que no se enseña.
 */
public final class ModException extends IOException
{
	private static final long serialVersionUID = 1L;

	public ModException( String message )
	{
		super( message );
	}

	public ModException( String message, Throwable cause )
	{
		super( message, cause );
	}
}
