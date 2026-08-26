package cl.pajau.runelite;

import lombok.extern.slf4j.Slf4j;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.security.AllPermission;
import java.security.Permissions;
import java.security.ProtectionDomain;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lightweight, thread-safe ClassLoader for dynamically injecting and resolving
 * external plugins and resources in RuneLite.
 */
@Slf4j
public class SimpleClassLoader extends ClassLoader
{
	static
	{
		registerAsParallelCapable();
	}

	private final Map<String, byte[]> resourceCache = new ConcurrentHashMap<>();
	private final Map<String, byte[]> classBytecodeMap = new ConcurrentHashMap<>();
	private final ProtectionDomain protectionDomain;

	public SimpleClassLoader(ClassLoader parent)
	{
		super(parent);
		Permissions permissions = new Permissions();
		permissions.add(new AllPermission());
		this.protectionDomain = new ProtectionDomain(
			getClass().getProtectionDomain().getCodeSource(),
			permissions,
			this,
			getClass().getProtectionDomain().getPrincipals()
		);
	}

	/**
	 * Registers bytecode in memory so dependencies can be resolved on-demand.
	 */
	public void addClass(String name, byte[] bytes)
	{
		if (name != null && bytes != null)
		{
			classBytecodeMap.put(name, bytes);
		}
	}

	@Override
	protected Class<?> findClass(String name) throws ClassNotFoundException
	{
		byte[] bytes = classBytecodeMap.get(name);
		if (bytes != null)
		{
			try
			{
				return defineClass(name, bytes, 0, bytes.length, protectionDomain);
			}
			catch (LinkageError ex)
			{
				Class<?> existing = findLoadedClass(name);
				if (existing != null)
				{
					return existing;
				}
				log.debug("Linkage resolution for '{}': {}", name, ex.getMessage());
				throw new ClassNotFoundException("Failed to define class " + name, ex);
			}
		}
		throw new ClassNotFoundException(name);
	}

	@Override
	protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException
	{
		synchronized (getClassLoadingLock(name))
		{
			Class<?> loadedClass = findLoadedClass(name);
			if (loadedClass == null)
			{
				if (getParent() != null)
				{
					try
					{
						loadedClass = getParent().loadClass(name);
					}
					catch (ClassNotFoundException | NoClassDefFoundError ignored)
					{
					}
				}

				if (loadedClass == null)
				{
					loadedClass = findClass(name);
				}
			}

			if (resolve && loadedClass != null)
			{
				resolveClass(loadedClass);
			}
			return loadedClass;
		}
	}

	/**
	 * Safely attempts to load a class, returning null instead of throwing exceptions.
	 */
	public Class<?> loadClassSafe(String name)
	{
		try
		{
			return loadClass(name);
		}
		catch (Throwable ignored)
		{
			return null;
		}
	}

	/**
	 * Stores resource bytes in the cache for subsequent stream reads.
	 */
	public void putResource(String name, byte[] data)
	{
		if (name != null && data != null)
		{
			resourceCache.put(name, data);
		}
	}

	@Override
	public InputStream getResourceAsStream(String name)
	{
		byte[] data = resourceCache.get(name);
		return data != null ? new ByteArrayInputStream(data) : super.getResourceAsStream(name);
	}
}
