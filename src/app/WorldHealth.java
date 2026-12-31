package app;

import static app.Texts.tr;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;

import view.components.When;

/**
 * Lo que le pasa ahora mismo al mundo abierto: el sitio ÚNICO al que llega todo
 * lo que falla mientras se juega, y del que la pantalla saca sus avisos.
 *
 * <p>Existe por el 30-dic-2026: una copia falló y la pantalla siguió en «Al
 * día», y un servidor pasó hora y media escribiendo en ficheros borrados sin que
 * nada lo dijera. Cada fallo estaba en el registro; ninguno, a la vista.</p>
 *
 * <p>Un problema se queda hasta que se arregla, no hasta que pasa un rato. Aquí
 * no hay nada de Swing: quien pinta escucha con {@link #listen} y pregunta
 * {@link #lines}.</p>
 */
public final class WorldHealth
{

	// ---- FASE 1 — Contratos --------------------------------------------------

	public enum Severity
	{
		/** Conviene saberlo; no hay que hacer nada. */
		NOTICE,
		/** Se está arreglando solo o puede esperar. */
		WARNING,
		/** Se puede perder algo si nadie hace nada. */
		SERIOUS
	}

	/** El único botón que lleva cada aviso. */
	public enum Remedy
	{
		RETRY_COPY, SIGN_IN,
		/** Lo que hace falta ya tiene su botón en la cabecera: dos iguales en la misma pantalla sobran. */
		STOP_WORLD,
		COPY_REPORT, RECONNECT, UNDERSTOOD
	}

	/** En el orden en que se enseñan: primero lo que más se puede perder. */
	public enum Kind
	{
		CHANGED_BELOW, NOT_THE_HOST, COPY,
		/** Desde fuera no se puede entrar. */
		NOT_REACHABLE,
		LITTLE_SPACE, OTHER_COPY, INSIDE
	}

	/** Un aviso ya redactado en el idioma de ahora. */
	public record Line( Kind kind, Severity severity, String what, Remedy remedy )
	{
	}

	/**
	 * Cómo van las copias.
	 *
	 * @param last         última que confirmó GitHub, o null
	 * @param failingSince primer fallo desde entonces, o null si van bien
	 * @param next         cuándo toca la siguiente, o null si no hay ninguna puesta
	 * @param told         lo que hay que leer cuando la causa sola no basta: qué fichero no cabe
	 */
	public record Copies( Instant last, Instant failingSince, Failure failure, Instant next, String told )
	{
		Copies( Instant last, Instant failingSince, Failure failure, Instant next )
		{
			this( last, failingSince, failure, next, null );
		}

		public boolean failing()
		{
			return failingSince != null;
		}
	}

	private record Raised( Severity severity, Supplier<String> what, Remedy remedy )
	{
	}

	/** Media hora sin copia es lo que se puede perder si el ordenador se rompe: ya no es un tropiezo. */
	static final Duration TOO_LONG_WITHOUT_COPY = Duration.ofMinutes( 30 );

	private static final WorldHealth CURRENT = new WorldHealth( Instant::now );

	private final Supplier<Instant> clock;
	private final Map<Kind, Raised> raised = new EnumMap<>( Kind.class );
	private final Set<Kind> announced = EnumSet.noneOf( Kind.class );
	private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
	private Copies copies = new Copies( null, null, null, null );

	WorldHealth( Supplier<Instant> clock )
	{
		this.clock = clock;
	}

	public static WorldHealth current()
	{
		return CURRENT;
	}

	public void listen( Runnable listener )
	{
		listeners.add( listener );
	}

	// ---- FASE 2 — Lo que se le cuenta ----------------------------------------

	/** Empieza una partida: lo de la anterior ya no dice nada de esta. */
	public void worldOpened()
	{
		synchronized( this )
		{
			raised.clear();
			announced.clear();
			copies = new Copies( clock.get(), null, null, null );
		}
		tell();
	}

	/** Con el mundo parado no queda copia pendiente ni ficheros abiertos que vigilar. */
	/** Se abre otra carpeta: lo de la anterior no es de esta. */
	public void otherWorld()
	{
		synchronized( this )
		{
			raised.clear();
			announced.clear();
			copies = new Copies( null, null, null, null );
		}
		tell();
	}

	public void worldClosed()
	{
		synchronized( this )
		{
			raised.keySet().removeAll( EnumSet.of( Kind.CHANGED_BELOW, Kind.LITTLE_SPACE, Kind.NOT_REACHABLE ) );
			copies = new Copies( copies.last(), copies.failingSince(), copies.failure(), null, copies.told() );
		}
		tell();
	}

	public void copied()
	{
		synchronized( this )
		{
			copies = new Copies( clock.get(), null, null, copies.next() );
			announced.remove( Kind.COPY );
		}
		tell();
	}

	public void copyFailed( Failure failure )
	{
		copyFailed( failure, null );
	}

	public void copyFailed( Failure failure, String told )
	{
		synchronized( this )
		{
			Instant since = copies.failing() ? copies.failingSince() : clock.get();
			copies = new Copies( copies.last(), since, failure, copies.next(), told );
		}
		tell();
	}

	public void nextCopyAt( Instant next )
	{
		synchronized( this )
		{
			copies = new Copies( copies.last(), copies.failingSince(), copies.failure(), next, copies.told() );
		}
		tell();
	}

	/** {@code what} se vuelve a pedir cada vez que se pinta: el idioma puede cambiar con el aviso puesto. */
	public void raise( Kind kind, Severity severity, Remedy remedy, Supplier<String> what )
	{
		synchronized( this )
		{
			raised.put( kind, new Raised( severity, what, remedy ) );
		}
		tell();
	}

	public void settle( Kind kind )
	{
		boolean changed;
		synchronized( this )
		{
			changed = raised.remove( kind ) != null;
			announced.remove( kind );
		}
		if( changed )
			tell();
	}

	// ---- FASE 3 — Lo que se le pregunta --------------------------------------

	public synchronized Copies copies()
	{
		return copies;
	}

	public synchronized boolean has( Kind kind )
	{
		return raised.containsKey( kind );
	}

	/** Lo que se juega no esta llegando a GitHub, falle la copia o no se llegue ni a intentar. */
	public synchronized boolean isBehind()
	{
		return copies.failing() || raised.containsKey( Kind.CHANGED_BELOW ) || raised.containsKey( Kind.NOT_THE_HOST );
	}

	/** Se esta perdiendo algo, o se va a perder: nada de esto puede ir al lado de un «todo bien». */
	public boolean isSerious()
	{
		return lines().stream().anyMatch( line -> line.severity() == Severity.SERIOUS );
	}

	public synchronized List<Line> lines()
	{
		List<Line> result = new ArrayList<>();
		for( Kind kind : Kind.values() )
		{
			if( kind == Kind.COPY && copies.failing() )
				result.add( copyLine() );
			Raised one = raised.get( kind );
			if( one != null )
				result.add( new Line( kind, one.severity(), one.what().get(), one.remedy() ) );
		}
		return result;
	}

	private Line copyLine()
	{
		Failure failure = copies.failure();
		boolean tooLong = Duration.between( copies.last() == null ? copies.failingSince() : copies.last(), clock.get() )
				.compareTo( TOO_LONG_WITHOUT_COPY ) >= 0;
		boolean serious = tooLong || !failure.passes();
		String cause    = failure.what();
		// Un tropiezo se cuenta por su causa; lo serio, por lo que se lleva sin copiar
		StringBuilder what = new StringBuilder();
		if( copies.told() != null )
			what.append( copies.told() );
		else if( serious && copies.last() != null )
			what.append( tr( "Not copied since {0}: {1}.", When.from( copies.last() ), cause ) );
		else
			what.append( cause.substring( 0, 1 ).toUpperCase() ).append( cause.substring( 1 ) ).append( '.' );
		// Con el disco lleno, o con ficheros cambiados por debajo, no se puede prometer que
		// lo de aqui este entero
		if( failure != Failure.DISK_FULL && !raised.containsKey( Kind.CHANGED_BELOW ) )
			what.append( ' ' ).append( !failure.passes() || copies.next() == null ? tr( "The world is safe on this computer." )
					: tr( "The world is safe on this computer; it is tried again {0}.", When.soon( copies.next() ) ) );
		// Lo de la sesion ya lo dice su boton
		if( !failure.todo().isEmpty() && copies.told() == null && failure != Failure.SESSION_EXPIRED )
			what.append( ' ' ).append( failure.todo() );
		return new Line( Kind.COPY, serious ? Severity.SERIOUS : Severity.WARNING, what.toString(),
				failure == Failure.SESSION_EXPIRED ? Remedy.SIGN_IN : Remedy.RETRY_COPY );
	}

	// ---- FASE 4 — Avisar -----------------------------------------------------

	/** La ventana puede estar tapada por el juego: lo serio sale también en el escritorio, una vez. */
	private void tell()
	{
		List<Line> fresh = new ArrayList<>();
		synchronized( this )
		{
			for( Line line : lines() )
			{
				if( line.severity() == Severity.SERIOUS && announced.add( line.kind() ) )
					fresh.add( line );
			}
		}
		fresh.forEach( line -> Notifier.notifyProblem( "Endershare", line.what() ) );
		listeners.forEach( Runnable::run );
	}
}
