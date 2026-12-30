package view.dashboard;

import static app.Texts.tr;
import static view.dashboard.DashboardTheme.PANEL_BACKGROUND;
import static view.dashboard.DashboardTheme.STOP_TINT;
import static view.dashboard.DashboardTheme.TEXT;
import static view.dashboard.DashboardTheme.WARN_TINT;

import java.awt.Color;
import java.util.List;
import java.util.function.Consumer;

import javax.swing.BorderFactory;
import javax.swing.JPanel;

import app.WorldHealth.Line;
import app.WorldHealth.Remedy;
import app.WorldHealth.Severity;
import view.components.Layouts;
import view.components.Status;
import view.components.Ui;
import view.dashboard.DashboardTheme.ButtonKind;

/**
 * Los avisos del mundo abierto, bajo el título de todas sus páginas: una franja
 * por problema, con lo que pasa y un solo botón. Sin problemas no ocupa nada.
 */
final class HealthBanner extends JPanel
{

	private final Consumer<Line> remedy;
	private List<Line> shown = List.of();

	HealthBanner( Consumer<Line> remedy )
	{
		super( new Layouts.Stack( 8 ) );
		this.remedy = remedy;
		setOpaque( false );
		setBorder( BorderFactory.createEmptyBorder( 8, 0, 0, 0 ) );
		setVisible( false );
	}

	void show( List<Line> lines )
	{
		// Se pregunta cada pocos segundos: rehacer la franja con el mismo texto le
		// quitaba el botón de debajo del ratón
		if( lines.equals( shown ) )
			return;
		shown = List.copyOf( lines );
		removeAll();
		shown.forEach( line -> add( strip( line ) ) );
		setVisible( !shown.isEmpty() );
		revalidate();
		repaint();
	}

	private JPanel strip( Line line )
	{
		boolean alreadyInTheHeader = line.remedy() == Remedy.STOP_WORLD;
		JPanel content = alreadyInTheHeader ? Ui.stack( 0, Ui.paragraph( line.what(), TEXT ) )
				: Ui.columns( 16, new double[]{ -1, 0 }, Ui.paragraph( line.what(), TEXT ),
						Ui.button( word( line.remedy() ), ButtonKind.SECONDARY, () -> remedy.accept( line ) ) );
		JPanel strip = Ui.stack( 0, content );
		strip.setOpaque( true );
		strip.setBackground( tint( line.severity() ) );
		strip.setBorder( BorderFactory.createCompoundBorder(
				BorderFactory.createMatteBorder( 0, 2, 0, 0, status( line.severity() ).color() ),
				BorderFactory.createEmptyBorder( 10, 14, 10, 10 ) ) );
		return strip;
	}

	static Status status( Severity severity )
	{
		return switch( severity )
		{
			case SERIOUS -> Status.BAD;
			case WARNING -> Status.WARN;
			case NOTICE -> Status.BUSY;
		};
	}

	private static Color tint( Severity severity )
	{
		return switch( severity )
		{
			case SERIOUS -> STOP_TINT;
			case WARNING -> WARN_TINT;
			case NOTICE -> PANEL_BACKGROUND;
		};
	}

	private static String word( Remedy remedy )
	{
		return switch( remedy )
		{
			case RETRY_COPY -> tr( "Retry now" );
			case SIGN_IN -> tr( "Sign in" );
			case STOP_WORLD -> tr( "Stop world" );
			case COPY_REPORT -> tr( "Copy report" );
			case UNDERSTOOD -> tr( "Got it" );
		};
	}
}
