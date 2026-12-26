package view.components;

import java.awt.Component;
import java.awt.Container;
import java.awt.Dimension;
import java.awt.Insets;
import java.awt.LayoutManager;

/**
 * Los dos repartos de la interfaz: apilar a todo el ancho y poner en columnas.
 * Existen porque BoxLayout exige alinear y topar cada hijo a mano, y un olvido
 * se ve como un bloque descolocado o un texto cortado.
 */
public final class Layouts
{
	private Layouts()
	{
	}

	/** De arriba abajo, cada hijo a todo el ancho y con el alto que pida a ESE ancho. */
	public static final class Stack implements LayoutManager
	{
		private final int gap;

		public Stack( int gap )
		{
			this.gap = gap;
		}

		@Override
		public Dimension preferredLayoutSize( Container parent )
		{
			Insets insets = parent.getInsets();
			int available = parent.getWidth() - insets.left - insets.right;
			int width = 0;
			int height = 0;
			for( Component child : parent.getComponents() )
			{
				if( !child.isVisible() )
					continue;
				Dimension size = measure( child, available );
				width = Math.max( width, size.width );
				height += (height == 0 ? 0 : gap) + size.height;
			}
			return new Dimension( width + insets.left + insets.right, height + insets.top + insets.bottom );
		}

		@Override
		public Dimension minimumLayoutSize( Container parent )
		{
			return new Dimension( 0, preferredLayoutSize( parent ).height );
		}

		@Override
		public void layoutContainer( Container parent )
		{
			Insets insets = parent.getInsets();
			int available = parent.getWidth() - insets.left - insets.right;
			int top = insets.top;
			for( Component child : parent.getComponents() )
			{
				if( !child.isVisible() )
					continue;
				int height = measure( child, available ).height;
				child.setBounds( insets.left, top, available, height );
				top += height + gap;
			}
		}

		// Un texto que parte lineas solo sabe su alto cuando ya conoce su ancho
		private static Dimension measure( Component child, int available )
		{
			if( available > 0 && child.getWidth() != available )
				child.setSize( available, child.getHeight() );
			return child.getPreferredSize();
		}

		@Override
		public void addLayoutComponent( String name, Component component )
		{
		}

		@Override
		public void removeLayoutComponent( Component component )
		{
		}
	}

	/**
	 * Columnas: un numero positivo es un ancho fijo en puntos, uno negativo es
	 * una parte de lo que sobra y cero es «lo que pida el hijo». Los hijos van
	 * centrados en vertical, o a todo el alto si {@code fill}.
	 */
	public static final class Columns implements LayoutManager
	{
		private final int gap;
		private final boolean fill;
		private final double[] spec;
		private int minimumHeight = 0;

		/** Alto que se guarda aunque el hijo mas alto este oculto: la fila no da un salto al aparecer su boton. */
		public Columns keeping( int height )
		{
			minimumHeight = height;
			return this;
		}

		public Columns( int gap, boolean fill, double... spec )
		{
			this.gap = gap;
			this.fill = fill;
			this.spec = spec;
		}

		private int[] widths( Container parent, int available )
		{
			int count = parent.getComponentCount();
			int[] widths = new int[count];
			double shares = 0;
			int used = 0;
			int visible = 0;
			for( int index = 0; index < count; index++ )
			{
				Component child = parent.getComponent( index );
				if( !child.isVisible() )
					continue;
				visible++;
				double column = spec[index];
				if( column < 0 )
					shares -= column;
				else
					widths[index] = column > 0 ? (int) column : child.getPreferredSize().width;
				used += widths[index];
			}
			int spare = Math.max( 0, available - used - gap * Math.max( 0, visible - 1 ) );
			// El resto de la division va a las ultimas: sin esto el borde derecho se
			// queda uno o dos puntos corto y no casa con el de los demas bloques
			double assigned = 0;
			int given = 0;
			for( int index = 0; index < count; index++ )
			{
				if( spec[index] < 0 && parent.getComponent( index ).isVisible() )
				{
					assigned += -spec[index];
					int upTo = (int) Math.round( spare * assigned / shares );
					widths[index] = upTo - given;
					given = upTo;
				}
			}
			return widths;
		}

		@Override
		public Dimension preferredLayoutSize( Container parent )
		{
			Insets insets = parent.getInsets();
			int available = parent.getWidth() - insets.left - insets.right;
			int[] widths = widths( parent, available );
			int width = 0;
			int height = minimumHeight;
			for( int index = 0; index < widths.length; index++ )
			{
				Component child = parent.getComponent( index );
				if( !child.isVisible() )
					continue;
				if( available > 0 && child.getWidth() != widths[index] )
					child.setSize( widths[index], child.getHeight() );
				Dimension size = child.getPreferredSize();
				width += (width == 0 ? 0 : gap) + (spec[index] > 0 ? (int) spec[index] : size.width);
				height = Math.max( height, size.height );
			}
			return new Dimension( width + insets.left + insets.right, height + insets.top + insets.bottom );
		}

		@Override
		public Dimension minimumLayoutSize( Container parent )
		{
			return new Dimension( 0, preferredLayoutSize( parent ).height );
		}

		@Override
		public void layoutContainer( Container parent )
		{
			Insets insets = parent.getInsets();
			int inner = parent.getHeight() - insets.top - insets.bottom;
			int[] widths = widths( parent, parent.getWidth() - insets.left - insets.right );
			int left = insets.left;
			for( int index = 0; index < widths.length; index++ )
			{
				Component child = parent.getComponent( index );
				if( !child.isVisible() )
					continue;
				int height = fill ? inner : Math.min( inner, child.getPreferredSize().height );
				child.setBounds( left, insets.top + (inner - height) / 2, widths[index], height );
				left += widths[index] + gap;
			}
		}

		@Override
		public void addLayoutComponent( String name, Component component )
		{
		}

		@Override
		public void removeLayoutComponent( Component component )
		{
		}
	}

	/** Botones pegados a la derecha, a ras del borde: FlowLayout deja siempre un hueco de mas al final. */
	public static final class Trailing implements LayoutManager
	{
		private final int gap;

		public Trailing( int gap )
		{
			this.gap = gap;
		}

		@Override
		public Dimension preferredLayoutSize( Container parent )
		{
			int width = 0;
			int height = 0;
			for( Component child : parent.getComponents() )
			{
				if( !child.isVisible() )
					continue;
				Dimension size = child.getPreferredSize();
				width += (width == 0 ? 0 : gap) + size.width;
				height = Math.max( height, size.height );
			}
			return new Dimension( width, height );
		}

		@Override
		public Dimension minimumLayoutSize( Container parent )
		{
			return preferredLayoutSize( parent );
		}

		@Override
		public void layoutContainer( Container parent )
		{
			int left = parent.getWidth() - preferredLayoutSize( parent ).width;
			for( Component child : parent.getComponents() )
			{
				if( !child.isVisible() )
					continue;
				Dimension size = child.getPreferredSize();
				child.setBounds( left, (parent.getHeight() - size.height) / 2, size.width, size.height );
				left += size.width + gap;
			}
		}

		@Override
		public void addLayoutComponent( String name, Component component )
		{
		}

		@Override
		public void removeLayoutComponent( Component component )
		{
		}
	}
}
