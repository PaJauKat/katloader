package cl.pajau.runelite;

import com.google.common.io.ByteStreams;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.RuneLite;
import net.runelite.client.eventbus.EventBus;
import net.runelite.client.events.ExternalPluginsChanged;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginInstantiationException;
import net.runelite.client.plugins.PluginManager;
import net.runelite.client.ui.SplashScreen;

import javax.inject.Inject;
import javax.swing.SwingUtilities;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.jar.JarFile;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Controller responsible for orchestrating the discovery, dynamic class loading,
 * and lifecycle management of external and sideloaded plugins in RuneLite.
 */
@Slf4j
public class HijackedClientBackup
{
	private static final String KAT_MANAGER_PACKAGE = "com.katmanager";
	private static final CountDownLatch KAT_PLUGIN_AUTHENTICATION_SIGNAL = new CountDownLatch(1);

	@Inject
	private PluginManager pluginManager;

	@Inject
	private EventBus eventBus;

	private final SimpleClassLoader simpleLoader = new SimpleClassLoader(getClass().getClassLoader());
	private final Set<Class<? extends Plugin>> loadedPluginClasses = Collections.synchronizedSet(new HashSet<>());
	private final Set<Path> loadedJarPaths = Collections.synchronizedSet(new HashSet<>());
	private Path katPluginJar;

	public void start()
	{
		new Thread(() ->
		{
			// Wait for splash screen to close so RuneLite is fully initialized
			while (SplashScreen.isOpen())
			{
				try
				{
					Thread.sleep(100);
				}
				catch (InterruptedException ex)
				{
					Thread.currentThread().interrupt();
					log.warn("KatPlugins loader thread interrupted during splash wait", ex);
					return;
				}
			}

			log.info("RuneLite splash screen closed. Initializing external plugins...");

			boolean canLoadAllPlugins = false;
			String localToken = BackendUtils.obtainLocalToken();
			if (localToken == null)
			{
				log.warn("No local auth token found");
			}
			else
			{
				try
				{
					if (!BackendUtils.verifyWithjaucl(localToken))
					{
						log.warn("Local token failed remote verification");
					}
					else
					{
						canLoadAllPlugins = true;
					}
				}
				catch (Exception e)
				{
					log.error("Error while verifying local token: {}", e.getMessage(), e);
				}
			}

			// 1. Load primary KatPlugin
			boolean katPluginLoaded = loadKatPlugin();

			// 2. Load additional plugins immediately when the local token is valid.
			if (canLoadAllPlugins)
			{
				loadAllPlugins();
			}
			else if (katPluginLoaded && awaitKatPluginAuthentication())
			{
				// KatPlugin handles the interactive authentication and releases the
				// latch through signalKatPluginAuthenticated().
				loadAllPlugins();
			}
			else if (!katPluginLoaded)
			{
				log.warn("Cannot wait for KatPlugin authentication because KatPlugin was not loaded");
			}
		}, "KatPlugins-Loader").start();
	}

	/**
	 * Signals that KatPlugin completed its interactive authentication successfully.
	 *
	 * <p>KatPlugin should call this method from its successful authentication
	 * callback. The call is safe if it happens before the loader reaches the wait.</p>
	 */
	public static void signalKatPluginAuthenticated()
	{
		log.info("KatPlugin authentication signal received");
		KAT_PLUGIN_AUTHENTICATION_SIGNAL.countDown();
	}

	private boolean awaitKatPluginAuthentication()
	{
		log.info("Local authentication unavailable. Waiting for KatPlugin authentication signal...");
		try
		{
			KAT_PLUGIN_AUTHENTICATION_SIGNAL.await();
			log.info("KatPlugin authentication completed. Loading remaining plugins...");
			return true;
		}
		catch (InterruptedException e)
		{
			Thread.currentThread().interrupt();
			log.warn("Interrupted while waiting for KatPlugin authentication", e);
			return false;
		}
	}

	private boolean loadKatPlugin()
	{
		List<Path> jarPaths = findJars();
		Path katJar = null;
		List<ClassByte> katClasses = new ArrayList<>();

		for (Path jarPath : jarPaths)
		{
			List<ClassByte> classes = listFilesInJar(jarPath);
			boolean isKat = classes.stream().anyMatch(cb -> isKatManagerClass(cb.getName()));
			if (isKat)
			{
				katJar = jarPath;
				// Only start KatPlugin classes. Other plugins bundled in the same
				// JAR remain available as dependencies but are not started here.
				katClasses = classes.stream()
					.filter(cb -> isKatManagerClass(cb.getName()))
					.collect(Collectors.toList());
				break;
			}
		}

		if (katJar == null || katClasses.isEmpty())
		{
			log.warn("KatPlugin jar not found in external/sideloaded plugin directories");
			return false;
		}

		log.info("Found KatPlugin jar: {}", katJar.getFileName());
		katPluginJar = katJar;
		loadedJarPaths.add(katJar);
		loadClassesAndStartPlugins(katClasses, "KatPlugin");
		return true;
	}

	private boolean isKatManagerClass(String className)
	{
		return className.equals(KAT_MANAGER_PACKAGE)
			|| className.startsWith(KAT_MANAGER_PACKAGE + ".");
	}

	private void loadAllPlugins()
	{
		List<Path> jarPaths = findJars();
		List<ClassByte> allClasses = new ArrayList<>();

		for (Path jarPath : jarPaths)
		{
			boolean isKatJar = Objects.equals(jarPath, katPluginJar);

			// KatPlugin was already loaded from this JAR, but the JAR can also
			// contain other plugins that must be loaded in this second phase.
			if (loadedJarPaths.contains(jarPath) && !isKatJar)
			{
				continue;
			}

			List<ClassByte> classes = listFilesInJar(jarPath);
			if (isKatJar)
			{
				// KatPlugin classes were already handled by loadKatPlugin().
				// Keep only the other classes from this JAR for this phase.
				classes = classes.stream()
					.filter(cb -> !isKatManagerClass(cb.getName()))
					.collect(Collectors.toList());
			}
			else
			{
				loadedJarPaths.add(jarPath);
			}

			allClasses.addAll(classes);
		}

		if (allClasses.isEmpty())
		{
			log.info("No additional external plugins to load");
			return;
		}

		log.info("Loading {} classes from remaining external plugin jars...", allClasses.size());
		loadClassesAndStartPlugins(allClasses, "ExternalPlugins");
	}

	private void loadClassesAndStartPlugins(List<ClassByte> classes, String contextName)
	{
		// Pre-register all bytecode in classloader first so JVM can resolve dependencies recursively
		for (ClassByte cb : classes)
		{
			simpleLoader.addClass(cb.getName(), cb.getBytes());
		}

		List<Class<? extends Plugin>> newPluginClasses = new ArrayList<>();

		for (ClassByte cb : classes)
		{
			Class<?> loaded = simpleLoader.loadClassSafe(cb.getName());
			if (loaded != null && Plugin.class.isAssignableFrom(loaded) && !loaded.equals(Plugin.class))
			{
				@SuppressWarnings("unchecked")
				Class<? extends Plugin> pluginClass = (Class<? extends Plugin>) loaded;
				if (loadedPluginClasses.add(pluginClass))
				{
					log.info("[{}] Identified plugin class: {}", contextName, pluginClass.getName());
					newPluginClasses.add(pluginClass);
				}
				else
				{
					log.debug("[{}] Plugin class already loaded, skipping duplicate: {}", contextName, pluginClass.getName());
				}
			}
		}

		if (newPluginClasses.isEmpty())
		{
			log.debug("[{}] No new plugin classes to start", contextName);
			return;
		}

		startPlugins(newPluginClasses, contextName);
	}

	private void startPlugins(List<Class<? extends Plugin>> pluginClasses, String contextName)
	{
		try
		{
			List<Plugin> instantiated = pluginManager.loadPlugins(new ArrayList<>(pluginClasses), null);
			if (instantiated == null || instantiated.isEmpty())
			{
				log.warn("[{}] PluginManager returned no instantiated plugins", contextName);
				return;
			}

			List<Plugin> validPlugins = instantiated.stream()
				.filter(Objects::nonNull)
				.collect(Collectors.toList());

			SwingUtilities.invokeAndWait(() ->
			{
				for (Plugin plugin : validPlugins)
				{
					try
					{
						pluginManager.loadDefaultPluginConfiguration(Collections.singleton(plugin));
						pluginManager.startPlugin(plugin);
						log.info("[{}] Successfully started plugin: {} ({})", contextName, plugin.getName(), plugin.getClass().getName());
					}
					catch (PluginInstantiationException e)
					{
						log.error("[{}] Failed to start plugin '{}': {}", contextName, plugin.getName(), e.getMessage(), e);
					}
				}
			});

			eventBus.post(new ExternalPluginsChanged());
		}
		catch (PluginInstantiationException e)
		{
			log.error("[{}] Error loading plugins into PluginManager: {}", contextName, e.getMessage(), e);
		}
		catch (InterruptedException e)
		{
			Thread.currentThread().interrupt();
			log.warn("[{}] Interrupted while starting plugins on Swing thread", contextName, e);
		}
		catch (InvocationTargetException e)
		{
			log.error("[{}] Invocation error while starting plugins: {}", contextName, e.getTargetException().getMessage(), e);
		}
	}

	public List<Path> findJars()
	{
		Path externalPluginsDir = RuneLite.RUNELITE_DIR.toPath().resolve("externalplugins");
		Path sideloadedDir = RuneLite.RUNELITE_DIR.toPath().resolve("sideloaded-plugins");

		try
		{
			Files.createDirectories(externalPluginsDir);
			Files.createDirectories(sideloadedDir);
		}
		catch (IOException e)
		{
			log.debug("Plugin directories already exist or could not be created: {}", e.getMessage());
		}

		List<Path> jarFiles = new ArrayList<>();
		scanDirectoryForJars(externalPluginsDir, jarFiles);
		scanDirectoryForJars(sideloadedDir, jarFiles);
		return jarFiles;
	}

	private void scanDirectoryForJars(Path dir, List<Path> result)
	{
		if (!Files.exists(dir) || !Files.isDirectory(dir))
		{
			return;
		}

		try (Stream<Path> stream = Files.walk(dir))
		{
			stream.filter(Files::isRegularFile)
				.filter(path -> path.toString().endsWith(".jar"))
				.forEach(result::add);
		}
		catch (IOException e)
		{
			log.error("Failed to scan directory '{}' for jar files: {}", dir, e.getMessage());
		}
	}

	public List<ClassByte> listFilesInJar(Path jarPath)
	{
		List<ClassByte> classes = new ArrayList<>();
		if (!Files.exists(jarPath))
		{
			log.warn("Jar file does not exist: {}", jarPath);
			return classes;
		}

		try (JarFile jarFile = new JarFile(jarPath.toFile()))
		{
			jarFile.stream().forEach(jarEntry ->
			{
				if (jarEntry == null || jarEntry.isDirectory())
				{
					return;
				}

				try (InputStream inputStream = jarFile.getInputStream(jarEntry))
				{
					byte[] bytes = ByteStreams.toByteArray(inputStream);
					if (jarEntry.getName().endsWith(".class"))
					{
						String className = jarEntry.getName()
							.replace('/', '.')
							.substring(0, jarEntry.getName().length() - 6);
						classes.add(new ClassByte(bytes, className));
						simpleLoader.addClass(className, bytes);
					}
					else
					{
						simpleLoader.putResource(jarEntry.getName(), bytes);
					}
				}
				catch (IOException e)
				{
					log.error("Could not read entry '{}' in jar '{}': {}", jarEntry.getName(), jarPath.getFileName(), e.getMessage());
				}
			});
		}
		catch (IOException ex)
		{
			log.error("Error reading jar file '{}': {}", jarPath, ex.getMessage(), ex);
		}
		return classes;
	}
}
