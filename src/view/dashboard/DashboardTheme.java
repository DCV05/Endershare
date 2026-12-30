package view.dashboard;

import app.UiSettings;

import com.formdev.flatlaf.FlatDarkLaf;
import com.formdev.flatlaf.FlatLaf;
import com.formdev.flatlaf.FlatLightLaf;

import javax.swing.BorderFactory;
import javax.swing.JLabel;
import javax.swing.JRootPane;
import javax.swing.UIManager;
import javax.swing.border.Border;
import java.awt.Color;
import java.awt.Font;
import java.awt.Insets;
import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * Tokens visuales de Endershare: los de Innotraz ({@code frontend/styles/index.css}),
 * que a su vez son los del cliente de Soma. Letra del sistema, azul como unico
 * acento, esquinas rectas, lineas finas y sin sombras. Verde, ambar y rojo solo
 * dicen estado, nunca marca ni accion.
 *
 * Los colores son objetos vivos ({@link ThemeColor}): guardan el valor claro y
 * el oscuro y contestan con el del tema puesto. Cambiar de tema es repintar;
 * ningun componente tiene que volver a pedir su color.
 */
public final class DashboardTheme
{

	// ---- FASE 1 — Paleta ----------------------------------------------------

	private static volatile boolean dark = false;

	/** Un color con dos valores; todo Java2D lo lee por getRGB(), asi que basta con responder ahi. */
	public static final class ThemeColor extends Color
	{
		private final int lightRgb;
		private final int darkRgb;

		private ThemeColor( int lightRgb, int darkRgb )
		{
			super( lightRgb );
			this.lightRgb = lightRgb;
			this.darkRgb = darkRgb;
		}

		@Override
		public int getRGB()
		{
			return 0xFF000000 | (dark ? darkRgb : lightRgb);
		}
	}

	public static final Color APP_BACKGROUND     = new ThemeColor( 0xF6F6F5, 0x1A1A1C );
	public static final Color SIDEBAR_BACKGROUND = new ThemeColor( 0xF0F0EF, 0x1C1C1E );
	public static final Color PANEL_BACKGROUND   = new ThemeColor( 0xFFFFFF, 0x1D1D1F );
	public static final Color HOVER_BACKGROUND   = new ThemeColor( 0xEFEFEE, 0x242426 );
	public static final Color ACTIVE_BACKGROUND  = new ThemeColor( 0xE7E7E6, 0x28282A );
	public static final Color HAIRLINE           = new ThemeColor( 0xE0E0DE, 0x2C2C2E );
	public static final Color BORDER             = new ThemeColor( 0xCFCFCD, 0x3A3A3C );
	public static final Color TEXT               = new ThemeColor( 0x161617, 0xEDEDED );
	public static final Color TEXT_MUTED         = new ThemeColor( 0x6A6A6E, 0x909094 );
	public static final Color ACCENT             = new ThemeColor( 0x0B5C94, 0x7CC4F5 );
	public static final Color ON_ACCENT          = new ThemeColor( 0xFFFFFF, 0x0C1B26 );
	public static final Color OK                 = new ThemeColor( 0x15803D, 0x4ADE80 );
	public static final Color WARN               = new ThemeColor( 0xB45309, 0xFBBF24 );
	public static final Color STOP               = new ThemeColor( 0xDC2626, 0xEF4444 );
	public static final Color STOP_TINT          = new ThemeColor( 0xFCF2F2, 0x322123 );
	public static final Color WARN_TINT          = new ThemeColor( 0xFDF7EC, 0x2D281F );

	/** Cuatro tamaños y ninguno mas: rotulo, texto, titulo y cifra. */
	public static final int LABEL  = 12;
	public static final int BODY   = 13;
	public static final int TITLE  = 20;
	public static final int FIGURE = 24;

	private DashboardTheme()
	{
	}

	// ---- FASE 2 — Instalacion y cambio de tema ------------------------------

	/** Prepara el aspecto antes de construir ningun componente. */
	public static void install()
	{
		apply( UiSettings.theme() );
	}

	/** Pone un tema; con ventanas ya abiertas, las repinta en el sitio. */
	public static void apply( UiSettings.Theme theme )
	{
		dark = theme == UiSettings.Theme.DARK || (theme == UiSettings.Theme.SYSTEM && systemPrefersDark());
		if( dark )
			FlatDarkLaf.setup();
		else
			FlatLightLaf.setup();
		putDefaults();
		FlatLaf.updateUI();
	}

	public static boolean isDark()
	{
		return dark;
	}

	/** En macOS la barra de titulo la pinta el sistema: hay que decirle el tema elegido aqui. */
	public static void matchTitleBar( JRootPane window )
	{
		window.putClientProperty( "apple.awt.windowAppearance", dark ? "NSAppearanceNameDarkAqua" : "NSAppearanceNameAqua" );
	}

	/** Swing no sabe el tema del sistema: se pregunta a cada uno por su via. */
	private static boolean systemPrefersDark()
	{
		String system = System.getProperty( "os.name", "" ).toLowerCase( Locale.ROOT );
		boolean result = false;
		if( system.contains( "mac" ) )
			result = commandPrints( "Dark", "defaults", "read", "-g", "AppleInterfaceStyle" );
		else if( system.contains( "win" ) )
			result = commandPrints( "0x0", "reg", "query",
					"HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize", "/v", "AppsUseLightTheme" );
		return result;
	}

	private static boolean commandPrints( String expected, String... command )
	{
		boolean result = false;
		try
		{
			Process process = new ProcessBuilder( command ).redirectErrorStream( true ).start();
			if( process.waitFor( 2, TimeUnit.SECONDS ) )
				result = process.exitValue() == 0 && new String( process.getInputStream().readAllBytes() ).contains( expected );
			else
				process.destroyForcibly();
		}
		catch( IOException unavailable )
		{
			// Sin respuesta del sistema se queda en claro, que es su valor de fabrica
		}
		catch( InterruptedException interrupted )
		{
			Thread.currentThread().interrupt();
		}
		return result;
	}

	private static void putDefaults()
	{
		for( String key : new String[]{ "Panel.background", "OptionPane.background", "FileChooser.background", "RootPane.background" } )
			UIManager.put( key, APP_BACKGROUND );
		for( String key : new String[]{ "TextField.background", "PasswordField.background", "TextArea.background", "TextPane.background",
				"ComboBox.background", "ComboBox.buttonBackground", "ComboBox.popupBackground", "PopupMenu.background", "MenuItem.background",
				"List.background", "Table.background", "Tree.background", "ScrollPane.background", "Viewport.background", "Button.background",
				"FormattedTextField.background", "CheckBox.icon.background" } )
			UIManager.put( key, PANEL_BACKGROUND );
		for( String key : new String[]{ "Label.foreground", "TextField.foreground", "PasswordField.foreground", "TextArea.foreground",
				"TextPane.foreground", "ComboBox.foreground", "List.foreground", "Table.foreground", "Tree.foreground", "Button.foreground",
				"MenuItem.foreground", "MenuItem.selectionForeground", "List.selectionForeground", "ComboBox.selectionForeground",
				"Table.selectionForeground", "Tree.selectionForeground", "CheckBox.foreground", "OptionPane.messageForeground",
				"TitlePane.foreground", "ToolTip.foreground", "List.selectionInactiveForeground", "Table.selectionInactiveForeground" } )
			UIManager.put( key, TEXT );
		for( String key : new String[]{ "ComboBox.selectionBackground", "List.selectionBackground", "Table.selectionBackground",
				"Tree.selectionBackground", "List.selectionInactiveBackground", "Table.selectionInactiveBackground" } )
			UIManager.put( key, ACTIVE_BACKGROUND );
		for( String key : new String[]{ "Component.focusColor", "Component.focusedBorderColor", "TextField.caretForeground",
				"PasswordField.caretForeground", "TextArea.caretForeground", "CheckBox.icon.selectedBackground",
				"CheckBox.icon.selectedBorderColor", "CheckBox.icon.focusedBorderColor", "ProgressBar.foreground", "Component.linkColor" } )
			UIManager.put( key, ACCENT );
		for( String key : new String[]{ "Component.borderColor", "Button.borderColor", "PopupMenu.borderColor", "ToolTip.borderColor",
				"CheckBox.icon.borderColor", "ScrollBar.thumb" } )
			UIManager.put( key, BORDER );
		for( String key : new String[]{ "Separator.foreground", "ProgressBar.background", "TitlePane.borderColor" } )
			UIManager.put( key, HAIRLINE );
		UIManager.put( "ComboBox.disabledBackground", PANEL_BACKGROUND );
		UIManager.put( "MenuItem.selectionBackground", HOVER_BACKGROUND );
		UIManager.put( "MenuItem.underlineSelectionBackground", HOVER_BACKGROUND );
		UIManager.put( "CheckBox.icon.checkmarkColor", ON_ACCENT );
		UIManager.put( "TextField.placeholderForeground", TEXT_MUTED );
		UIManager.put( "PasswordField.placeholderForeground", TEXT_MUTED );
		UIManager.put( "TextField.selectionBackground", ACCENT );
		UIManager.put( "TextField.selectionForeground", ON_ACCENT );
		UIManager.put( "TextArea.selectionBackground", ACCENT );
		UIManager.put( "TextArea.selectionForeground", ON_ACCENT );
		UIManager.put( "ScrollBar.track", APP_BACKGROUND );
		UIManager.put( "ToolTip.background", PANEL_BACKGROUND );
		UIManager.put( "TitlePane.background", SIDEBAR_BACKGROUND );
		UIManager.put( "TitlePane.unifiedBackground", false );

		for( String key : new String[]{ "Component.arc", "Button.arc", "TextComponent.arc", "ProgressBar.arc", "CheckBox.arc", "ScrollBar.thumbArc",
				"Popup.borderCornerRadius", "PopupMenu.borderCornerRadius", "ComboBox.borderCornerRadius", "ToolTip.borderCornerRadius" } )
			UIManager.put( key, 0 );
		UIManager.put( "Popup.dropShadowPainted", false );
		UIManager.put( "Component.focusWidth", 0 );
		UIManager.put( "Component.innerFocusWidth", 1 );
		UIManager.put( "Button.default.boldText", false );
		UIManager.put( "ScrollBar.width", 10 );
		UIManager.put( "TextField.margin", new Insets( 6, 9, 6, 9 ) );
		UIManager.put( "PasswordField.margin", new Insets( 6, 9, 6, 9 ) );
		UIManager.put( "ComboBox.padding", new Insets( 6, 9, 6, 9 ) );
		UIManager.put( "MenuItem.margin", new Insets( 7, 10, 7, 16 ) );
		UIManager.put( "PopupMenu.borderInsets", new Insets( 4, 0, 4, 0 ) );
	}

	// ---- FASE 3 — Letra y etiquetas -----------------------------------------

	/** La letra del sistema, que FlatLaf ya elige por plataforma; en negrita, su semibold. */
	public static Font font( int style, int size )
	{
		Font base = style == Font.BOLD ? UIManager.getFont( "semibold.font" ) : UIManager.getFont( "defaultFont" );
		if( base == null )
			base = new Font( Font.SANS_SERIF, style, size );
		return base.deriveFont( (float) size );
	}

	/** Fija, solo donde se compara letra a letra: consola, direcciones y versiones. */
	public static Font mono( int size )
	{
		Font base = UIManager.getFont( "monospaced.font" );
		return base == null ? new Font( Font.MONOSPACED, Font.PLAIN, size ) : base.deriveFont( Font.PLAIN, (float) size );
	}

	public static JLabel label( String text, Color color, int size, int style )
	{
		JLabel label = new JLabel( text );
		label.setForeground( color );
		label.setFont( font( style, size ) );
		return label;
	}

	// ---- FASE 4 — Bordes y tipos de boton -----------------------------------

	public static Border sectionBorder()
	{
		return BorderFactory.createLineBorder( HAIRLINE );
	}

	public enum ButtonKind
	{
		/** La accion de la pantalla, rellena de azul: una como mucho. */
		PRIMARY,
		/** Con borde fino. */
		SECONDARY,
		/** Sin borde y en gris: menus «…». */
		QUIET,
		/** Sin borde y en azul: se repite en cada fila y tiene que verse que se puede pulsar. */
		LINK,
		/** Lo que para algo o no tiene vuelta atras, en rojo. */
		DANGER
	}
}
