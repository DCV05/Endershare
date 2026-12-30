package app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorldFileGuardTest
{
	@TempDir
	Path server;

	private Path region;
	private Path nether;

	@BeforeEach
	void aWorldAboutToStart() throws Exception
	{
		region = write( "world/region/r.0.0.mca" );
		nether = write( "world/DIM-1/region/r.0.0.mca" );
		write( "world/level.dat" );
		write( "backups/region/r.0.0.mca" );
		WorldFileGuard.remember( server );
	}

	@AfterEach
	void forget()
	{
		WorldFileGuard.forget();
	}

	private Path write( String name ) throws Exception
	{
		Path file = server.resolve( name );
		Files.createDirectories( file.getParent() );
		return Files.writeString( file, name );
	}

	/** Lo que hace el servidor: escribir una y otra vez en el fichero que abrio. */
	@Test
	void theServerWritingItsOwnFilesIsNotAProblem() throws Exception
	{
		try (RandomAccessFile open = new RandomAccessFile( region.toFile(), "rw" ))
		{
			open.setLength( 8192 );
			open.write( new byte[4096] );
		}
		write( "world/region/r.5.5.mca" );
		assertTrue( WorldFileGuard.replaced().isEmpty() );
	}

	/** Lo que hizo la copia del 30-dic-2026: otro fichero con el mismo nombre. */
	@Test
	void aFileSwappedForAnotherOrDeletedIsSeen() throws Exception
	{
		Path other = write( "llegado-de-github" );
		Files.move( other, region, StandardCopyOption.REPLACE_EXISTING );
		assertEquals( List.of( region ), WorldFileGuard.replaced() );

		Files.delete( nether );
		assertEquals( 2, WorldFileGuard.replaced().size() );
	}

	/** En un disco exFAT el fichero vacio cambia de numero al escribirle: no se puede saber si es otro. */
	@Test
	void anEmptyFileIsNotWatched() throws Exception
	{
		Path empty = write( "world/entities/r.0.0.mca" );
		Files.write( empty, new byte[0] );
		WorldFileGuard.remember( server );
		Files.move( write( "otro-numero" ), empty, StandardCopyOption.REPLACE_EXISTING );
		assertTrue( WorldFileGuard.replaced().isEmpty() );
	}

	@Test
	void withTheWorldStoppedNobodyIsWatching() throws Exception
	{
		Files.delete( region );
		WorldFileGuard.forget();
		assertTrue( WorldFileGuard.replaced().isEmpty() );
	}
}
