package view;

import app.UiSettings;
import view.dashboard.DashboardTheme;

import javax.swing.JComponent;
import java.util.Locale;

/**
 * Aplica a la aplicacion entera el tema y el idioma elegidos. El idioma tambien
 * se le dice a Swing: el selector de carpetas trae sus propios textos.
 */
public final class ThemeManager
{
	private ThemeManager()
	{
	}

	public static void setupSystemTheme()
	{
		applyLanguageToSwing();
		DashboardTheme.install();
	}

	public static void applyLanguageToSwing()
	{
		JComponent.setDefaultLocale( Locale.forLanguageTag( UiSettings.language().code() ) );
	}
}
