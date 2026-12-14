package ing.prometheusreengineer.minecraft.dawn.replay.agent;

import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Redirects the replay's hosts on the JDKs without {@code InetAddressResolverProvider} (before 18), where
 * {@link InetAddress} keeps its name services in a private static field:
 * <ul>
 *   <li>Java 8: {@code nameServices}, a list of {@code sun.net.spi.nameservice.NameService} tried in order until one
 *       answers. Ours goes first, answers the replay's hosts and refuses the rest, which the JDK's then answers.
 *   <li>Java 9 to 17: {@code nameService}, one {@code InetAddress$NameService}. Ours answers the replay's hosts and
 *       hands the rest to the JDK's. {@code java.net} is closed from 16 on, so the agent opens it to itself first.
 * </ul>
 * Both interfaces are the JDK's own, so they're named only as strings and implemented with a {@link Proxy}: the agent
 * is built for Java 8 against no JDK internals.
 */
final class NameServices {
    private NameServices() {}

    /** Installs ours, or returns false on a JDK that has neither field. */
    static boolean install(ReplayHosts replay, Instrumentation instrumentation) throws ReflectiveOperationException {
        Field single = field("nameService");
        if (single != null) {
            open(instrumentation);
            single.setAccessible(true);
            Object builtin = single.get(null);
            single.set(null, proxy(single.getType(), replay, builtin));
            return true;
        }
        Field list = field("nameServices");
        if (list != null) {
            list.setAccessible(true);
            Class<?> type = Class.forName("sun.net.spi.nameservice.NameService");
            List<Object> services = new ArrayList<>();
            services.add(proxy(type, replay, null));
            @SuppressWarnings("unchecked")
            List<Object> builtin = (List<Object>) list.get(null);
            services.addAll(builtin);
            list.set(null, services);
            return true;
        }
        return false;
    }

    private static Field field(String name) {
        try {
            return InetAddress.class.getDeclaredField(name);
        } catch (NoSuchFieldException e) {
            return null;
        }
    }

    /** Opens java.net to the agent's module (the unnamed one), through Java 9's Module API, by reflection. */
    private static void open(Instrumentation instrumentation) throws ReflectiveOperationException {
        Method getModule = Class.class.getMethod("getModule");
        Object javaBase = getModule.invoke(InetAddress.class);
        Object agent = getModule.invoke(NameServices.class);
        Class<?> module = Class.forName("java.lang.Module");
        Method redefine = Instrumentation.class.getMethod(
                "redefineModule", module, Set.class, Map.class, Map.class, Set.class, Map.class);
        redefine.invoke(instrumentation, javaBase, Collections.emptySet(), Collections.emptyMap(),
                Collections.singletonMap("java.net", Collections.singleton(agent)), Collections.emptySet(),
                Collections.emptyMap());
    }

    /**
     * A name service answering the replay's hosts. Anything else goes to {@code builtin}, or without one is refused
     * with {@link UnknownHostException}, which makes Java 8 ask its next service.
     */
    static Object proxy(Class<?> type, ReplayHosts replay, Object builtin) {
        InvocationHandler handler = (proxy, method, args) -> {
            switch (method.getName()) {
                case "equals":
                    return proxy == args[0];
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "toString":
                    return "prometheus-replay name service";
                default:
                    break;
            }
            if (method.getName().equals("lookupAllHostAddr") && replay.matches((String) args[0])) {
                return new InetAddress[] {replay.resolve((String) args[0])};
            }
            if (builtin == null) {
                throw new UnknownHostException(String.valueOf(args[0]));
            }
            try {
                method.setAccessible(true);
                return method.invoke(builtin, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        };
        return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler);
    }
}
