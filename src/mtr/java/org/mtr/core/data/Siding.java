// Derived from Transport-Simulation-Core d408c82, Copyright (c) 2023 Jonathan Ho.
// MIT license: licenses/Transport-Simulation-Core-MIT.txt. LCCMTR changes: see THIRD_PARTY_NOTICES.md.
package org.mtr.core.data;

import cn.lccmtr.mixin.MtrArrivalNumberAccessor;
import cn.lccmtr.mtr.MtrOperations;
import cn.lccmtr.mtr.MtrTuning;
import cn.lccmtr.mtr.SplitRun;
import cn.lccmtr.mtr.TimetableService;
import org.mtr.libraries.it.unimi.dsi.fastutil.booleans.BooleanLongImmutablePair;
import org.mtr.libraries.it.unimi.dsi.fastutil.doubles.DoubleArrayList;
import org.mtr.libraries.it.unimi.dsi.fastutil.longs.Long2LongAVLTreeMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.longs.Long2ObjectAVLTreeMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.longs.LongArrayList;
import org.mtr.libraries.it.unimi.dsi.fastutil.longs.LongSet;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.*;
import org.mtr.core.Main;
import org.mtr.core.directions.DirectionsFinder;
import org.mtr.core.generated.data.SidingSchema;
import org.mtr.core.oba.*;
import org.mtr.core.operation.ArrivalResponse;
import org.mtr.core.path.SidingPathFinder;
import org.mtr.core.serializer.ReaderBase;
import org.mtr.core.serializer.WriterBase;
import org.mtr.core.simulation.Simulator;
import org.mtr.core.tool.ConditionalList;
import org.mtr.core.tool.Utilities;
import org.mtr.legacy.data.DataFixer;

import org.jetbrains.annotations.Nullable;
import java.util.Collections;
import java.util.Random;
import java.util.function.BiConsumer;
import java.util.function.LongConsumer;

public final class Siding extends SidingSchema implements Utilities {

	private PathData defaultPathData;
	private String savedDuties = "";

	VehicleExtraData dutyExtra() {
		return VehicleExtraData.create(area.getId(), id, railLength, vehicleCars, pathSidingToMainRoute, pathMainRoute, pathMainRouteToSiding, defaultPathData, false, acceleration, deceleration, false, maxManualSpeed, manualToAutomaticTime);
	}

	public void resetSchedule() {
		departures.clear();
		tempReturnTimes.clear();
		vehicles.removeIf(v -> !v.getIsOnRoute());
		pathSidingToMainRoute.clear();
		pathMainRoute.clear();
		pathMainRouteToSiding.clear();
		sidingPathFinderSidingToMainRoute.clear();
		sidingPathFinderMainRouteToSiding.clear();
		trips.clear();
		platformTripStopTimes.clear();
		timeSegments.clear();
	}
	private double timeOffsetForRepeating;

	private final ObjectArrayList<SidingPathFinder<Depot, Siding, Station, Platform>> sidingPathFinderSidingToMainRoute = new ObjectArrayList<>();
	private final ObjectArrayList<SidingPathFinder<Station, Platform, Depot, Siding>> sidingPathFinderMainRouteToSiding = new ObjectArrayList<>();
	private final ObjectArrayList<PathData> pathMainRoute = new ObjectArrayList<>();
	private final ObjectArrayList<PathData> pathSidingToMainRoute = new ObjectArrayList<>();
	private final ObjectArrayList<PathData> pathMainRouteToSiding = new ObjectArrayList<>();
	private final ObjectArraySet<Vehicle> vehicles = new ObjectArraySet<>();
	private final ObjectImmutableList<ReaderBase> vehicleReaders;
	/**
	 * Trips this siding will serve
	 */
	private final ObjectArrayList<Trip> trips = new ObjectArrayList<>();
	/**
	 * Mapping of platform ID to stop times
	 */
	private record PlatformStop(Trip.StopTime time, double distance, boolean shared) {}
	private final Long2ObjectAVLTreeMap<ObjectArrayList<PlatformStop>> platformTripStopTimes = new Long2ObjectAVLTreeMap<>();
	/**
	 * Absolute departures (millis after 12am UTC) for this siding only
	 */
	private final LongArrayList departures = new LongArrayList();
	private final LongArrayList tempReturnTimes = new LongArrayList();
	/**
	 * Current path speed changes, used for calculating duration along path
	 */
	private final ObjectArrayList<TimeSegment> timeSegments = new ObjectArrayList<>();
	/**
	 * Mapping of departure indices to real time vehicle times
	 */
	private final Long2LongAVLTreeMap vehicleTimesAlongRoute = new Long2LongAVLTreeMap();

	public static final double ACCELERATION_DEFAULT = 1D / 250000;
	public static final double MAX_ACCELERATION = 1D / 50000;
	public static final double MIN_ACCELERATION = 1D / 2500000;
	private static final String KEY_PATH_SIDING_TO_MAIN_ROUTE = "pathSidingToMainRoute";
	private static final String KEY_PATH_MAIN_ROUTE_TO_SIDING = "pathMainRouteToSiding";
	private static final String KEY_VEHICLES = "vehicles";

	public Siding(Position position1, Position position2, double railLength, TransportMode transportMode, Data data) {
		super(getRailLength(railLength), position1, position2, transportMode, data);
		vehicleReaders = ObjectImmutableList.of();
	}

	public Siding(ReaderBase readerBase, Data data) {
		super(DataFixer.convertSiding(readerBase), data);
		readerBase.iterateReaderArray(KEY_PATH_SIDING_TO_MAIN_ROUTE, pathSidingToMainRoute::clear, readerBaseChild -> pathSidingToMainRoute.add(new PathData(readerBaseChild)));
		readerBase.iterateReaderArray(KEY_PATH_MAIN_ROUTE_TO_SIDING, pathMainRouteToSiding::clear, readerBaseChild -> pathMainRouteToSiding.add(new PathData(readerBaseChild)));
		vehicleReaders = savePathDataReaderBase(readerBase, KEY_VEHICLES);
		savedDuties = readerBase.getString("lccmtrDuties", "");
		updateData(readerBase);
		DataFixer.unpackSidingVehicleCars(readerBase, transportMode, railLength, vehicleCars);
		DataFixer.unpackSidingMaxVehicles(readerBase, value -> maxVehicles = value);
	}

	@Override
	public void updateData(ReaderBase readerBase) {
		super.updateData(readerBase);
		vehicles.removeIf(vehicle -> !vehicle.getIsOnRoute());
	}

	@Override
	public void serializeFullData(WriterBase writerBase) {
		super.serializeFullData(writerBase);
		writerBase.writeDataset(pathSidingToMainRoute, KEY_PATH_SIDING_TO_MAIN_ROUTE);
		writerBase.writeDataset(pathMainRouteToSiding, KEY_PATH_MAIN_ROUTE_TO_SIDING);
		writerBase.writeDataset(vehicles, KEY_VEHICLES);
		cn.lccmtr.mtr.GroupPaths.save(vehicles, writerBase);
	}

	/**
	 * Should only be called during initialization and when a siding is created (by building a siding rail)
	 */
	public void init() {
		tick();
		generatePathDistancesAndTimeSegments();
		if (area != null && defaultPathData != null) {
			vehicleReaders.forEach(readerBase -> vehicles.add(new Vehicle(VehicleExtraData.create(area.getId(), id, railLength, vehicleCars, pathSidingToMainRoute, pathMainRoute, pathMainRouteToSiding, defaultPathData, area.getRepeatInfinitely(), acceleration, deceleration, getIsManual(), maxManualSpeed, manualToAutomaticTime), this, readerBase, data)));
		}
		if (!savedDuties.isEmpty() && data instanceof Simulator simulator) {
			cn.lccmtr.mtr.GroupPaths.restore(simulator, vehicles, savedDuties);
			savedDuties = "";
		}
		// Automatically clamp acceleration and deceleration values
		setAcceleration(acceleration);
		setDeceleration(deceleration);
	}

	public double getRailLength() {
		return railLength;
	}

	public ObjectArrayList<VehicleCar> getVehicleCars() {
		return vehicleCars;
	}

	public boolean getIsManual() {
		return maxVehicles < 0;
	}

	public boolean getIsUnlimited() {
		return maxVehicles == 0;
	}

	public long getMaxVehicles() {
		return getIsManual() ? 1 : maxVehicles;
	}

	public int getDelayedVehicleSpeedIncreasePercentage() {
		return (int) delayedVehicleSpeedIncreasePercentage;
	}

	public int getDelayedVehicleReduceDwellTimePercentage() {
		return (int) delayedVehicleReduceDwellTimePercentage;
	}

	public int getTransportModeOrdinal() {
		return transportMode.ordinal();
	}

	public boolean getEarlyVehicleIncreaseDwellTime() {
		return earlyVehicleIncreaseDwellTime;
	}

	public double getMaxManualSpeed() {
		return maxManualSpeed;
	}

	public int getManualToAutomaticTime() {
		return (int) manualToAutomaticTime;
	}

	public double getAcceleration() {
		return acceleration;
	}

	public double getDeceleration() {
		return deceleration;
	}

	public void setVehicleCars(ObjectArrayList<VehicleCar> newVehicleCars) {
		vehicleCars.clear();
		double tempVehicleLength = 0;
		for (int i = 0; i < newVehicleCars.size(); i++) {
			final VehicleCar vehicleCar = newVehicleCars.get(i);
			if (tempVehicleLength + vehicleCar.getTotalLength(i == 0, true) > railLength) {
				break;
			}
			vehicleCars.add(vehicleCar);
			tempVehicleLength += vehicleCar.getTotalLength(i == 0, false);
			if (vehicleCars.size() >= transportMode.maxLength) {
				break;
			}
		}
	}

	public void setIsManual(boolean isManual) {
		maxVehicles = transportMode.continuousMovement ? 0 : isManual ? -1 : 1;
	}

	public void setUnlimitedVehicles(boolean unlimitedVehicles) {
		maxVehicles = transportMode.continuousMovement ? 0 : unlimitedVehicles ? 0 : 1;
	}

	public void setMaxVehicles(int newMaxVehicles) {
		maxVehicles = transportMode.continuousMovement ? 0 : Math.max(1, newMaxVehicles);
	}

	public void setDelayedVehicleSpeedIncreasePercentage(int delayedVehicleSpeedIncreasePercentage) {
		this.delayedVehicleSpeedIncreasePercentage = Utilities.clamp(delayedVehicleSpeedIncreasePercentage, 0, 100);
	}

	public void setDelayedVehicleReduceDwellTimePercentage(int delayedVehicleReduceDwellTimePercentage) {
		this.delayedVehicleReduceDwellTimePercentage = Utilities.clamp(delayedVehicleReduceDwellTimePercentage, 0, 100);
	}

	public void setEarlyVehicleIncreaseDwellTime(boolean earlyVehicleIncreaseDwellTime) {
		this.earlyVehicleIncreaseDwellTime = earlyVehicleIncreaseDwellTime;
	}

	public void setMaxManualSpeed(double maxManualSpeed) {
		this.maxManualSpeed = maxManualSpeed;
	}

	public void setManualToAutomaticTime(int manualToAutomaticTime) {
		this.manualToAutomaticTime = manualToAutomaticTime;
	}

	public void setAcceleration(double newAcceleration) {
		acceleration = transportMode.continuousMovement ? MAX_ACCELERATION : roundAcceleration(newAcceleration);
	}

	public void setDeceleration(double newDeceleration) {
		deceleration = transportMode.continuousMovement ? MAX_ACCELERATION : roundAcceleration(newDeceleration);
	}

	public void clearVehicles() {
		vehicles.clear();
	}

	public void generateRoute(Platform firstPlatform, @Nullable Platform lastPlatform, int stopIndex, long cruisingAltitude) {
		vehicles.removeIf(v -> v.dutyPath == null || !v.getIsOnRoute());
		pathSidingToMainRoute.clear();
		pathMainRouteToSiding.clear();
		sidingPathFinderSidingToMainRoute.clear();
		sidingPathFinderSidingToMainRoute.add(new SidingPathFinder<>(data, this, firstPlatform, -1));
		sidingPathFinderMainRouteToSiding.clear();
		if (lastPlatform != null) {
			sidingPathFinderMainRouteToSiding.add(new SidingPathFinder<>(data, lastPlatform, this, stopIndex));
		}
	}

	public boolean tick() {
		// Generate any pending paths
		SidingPathFinder.findPathTick(pathSidingToMainRoute, sidingPathFinderSidingToMainRoute, area == null ? 0 : area.getCruisingAltitude(), () -> finishGeneratingPath(false), (startSavedRail, endSavedRail) -> {
			Main.LOGGER.info("Path not found from {} siding {} to main route", getDepotName(), name);
			finishGeneratingPath(true);
		});
		SidingPathFinder.findPathTick(pathMainRouteToSiding, sidingPathFinderMainRouteToSiding, area == null ? 0 : area.getCruisingAltitude(), () -> {
			if (area != null) {
				if (SidingPathFinder.overlappingPaths(area.getPath(), pathMainRouteToSiding)) {
					pathMainRouteToSiding.remove(0);
				}
			}
			finishGeneratingPath(false);
		}, (startSavedRail, endSavedRail) -> {
			Main.LOGGER.info("Path not found from main route to {} siding {}", getDepotName(), name);
			finishGeneratingPath(true);
		});

		// Attempt to find a corresponding rail for this siding and return true if failed
		if (defaultPathData == null) {
			final Rail rail = Data.tryGet(data.positionsToRail, position1, position2);
			if (rail != null) {
				defaultPathData = new PathData(rail, id, 1, -1, 0, rail.railMath.getLength(), position1, rail.getStartAngle(position1), position2, rail.getStartAngle(position2));
			}
			return defaultPathData == null;
		} else {
			return false;
		}
	}

	public void initVehiclePositions(Object2ObjectAVLTreeMap<Position, Object2ObjectAVLTreeMap<Position, VehiclePosition>> vehiclePositions) {
		vehicles.forEach(vehicle -> vehicle.initVehiclePositions(vehiclePositions));
	}

	public boolean usesTimetable() {
		return data instanceof Simulator simulator && area != null && TimetableService.isTimetabled(simulator.dimension, area.getId());
	}

	public void simulateTrain(long millisElapsed, @Nullable ObjectArrayList<Object2ObjectAVLTreeMap<Position, Object2ObjectAVLTreeMap<Position, VehiclePosition>>> vehiclePositions) {
		vehicleTimesAlongRoute.clear();

		if (area == null) {
			vehicles.clear();
			pathMainRoute.clear();
			pathSidingToMainRoute.clear();
			pathMainRouteToSiding.clear();
			finishSimulation(millisElapsed, vehiclePositions);
			return;
		}

		final boolean splitPending = SplitRun.before(this);
		final boolean timetabled = usesTimetable();
		int occupiedSlots = vehicles.size();
		int trainsAtDepot = 0;
		boolean spawnTrain = !splitPending;

		final ObjectArraySet<Vehicle> trainsToRemove = new ObjectArraySet<>();
		final LongArrayList visitedDepartureIndices = new LongArrayList();
		for (final Vehicle vehicle : vehicles) {
			final SplitRun.Part part = vehicle.lccmtr$part();
			// Never simulate a restored half as a full train while its branch is loading.
			if (splitPending && (part != null || vehicle.dutyPath == null)) continue;
			if (part != null && part.isRear()) {
				// Simulated in SplitRun.after, but visible to departure checks throughout.
				if (part.sharesSlot()) occupiedSlots--;
				continue;
			}
			vehicle.simulate(millisElapsed, vehiclePositions, vehicleTimesAlongRoute);
			if (part != null && !vehicle.getIsOnRoute()) {
				trainsToRemove.add(vehicle);
				continue;
			}

			if (vehicle.closeToDepot()) {
				spawnTrain = false;
			}

			if (vehicle.getIsOnRoute()) {
				// A planned run has no entry in MTR's departures array, even after a mode change.
				if (!getIsUnlimited() && vehicle.getDepartureIndex() != TimetableService.PLANNED_DEPARTURE) {
					final long departureIndex = vehicle.getDepartureIndex();
					if (departureIndex < 0 && !getIsManual() || departureIndex >= departures.size() || visitedDepartureIndices.contains(departureIndex)) {
						trainsToRemove.add(vehicle);
					} else {
						visitedDepartureIndices.add(departureIndex);
					}
				}

				if (getIsManual() && departures.isEmpty()) {
					departures.add(vehicle.getSidingDepartureTime() - MILLIS_PER_DAY);
				}
			} else {
				if (vehicle.dutyPath != null) {
					vehicle.dutyPath = null;
					vehicle.vehicleExtraData = VehicleExtraData.create(area.getId(), id, railLength, vehicleCars, pathSidingToMainRoute, pathMainRoute, pathMainRouteToSiding, defaultPathData, area.getRepeatInfinitely(), acceleration, deceleration, getIsManual(), maxManualSpeed, manualToAutomaticTime);
					continue;
				}
				trainsAtDepot++;

				if (trainsAtDepot > 1) {
					trainsToRemove.add(vehicle);
				} else if (!timetabled && !pathSidingToMainRoute.isEmpty() && !getIsManual()) {
					final int departureIndex = matchDeparture();
					if (departureIndex >= 0 && departureIndex < departures.size()) {
						if (!transportMode.continuousMovement && vehicles.stream().anyMatch(checkVehicle -> checkVehicle.getDepartureIndex() == departureIndex)) {
							if (millisElapsed <= MILLIS_PER_HOUR) {
								Main.LOGGER.debug("Already deployed vehicle from {} for departure index {}", getDepotName(), departureIndex);
							}
						} else {
							vehicle.startUp(departureIndex, departures.getLong(departureIndex));
						}
					}
				}

				if (getIsManual()) {
					departures.clear();
				}
			}
		}

		// Keep one fixed consist available; do not spawn a replacement while it is away.
		if (defaultPathData != null && !vehicleCars.isEmpty() && spawnTrain && (!timetabled || vehicles.isEmpty())
				&& (getIsUnlimited() || occupiedSlots < getMaxVehicles())) {
			vehicles.add(new Vehicle(VehicleExtraData.create(area.getId(), id, railLength, vehicleCars, pathSidingToMainRoute, pathMainRoute, pathMainRouteToSiding, defaultPathData, area.getRepeatInfinitely(), acceleration, deceleration, getIsManual(), maxManualSpeed, manualToAutomaticTime), this, transportMode, data));
		}

		if (!trainsToRemove.isEmpty()) {
			trainsToRemove.forEach(vehicles::remove);
		}
		finishSimulation(millisElapsed, vehiclePositions);
	}

	private void finishSimulation(long millisElapsed, @Nullable ObjectArrayList<Object2ObjectAVLTreeMap<Position, Object2ObjectAVLTreeMap<Position, VehiclePosition>>> vehiclePositions) {
		SplitRun.after(this, millisElapsed, vehiclePositions);
		MtrOperations.reclaimShunts(this);
	}

	public void startGeneratingDepartures() {
		departures.clear();
		tempReturnTimes.clear();
		for (int i = 0; i < maxVehicles; i++) {
			tempReturnTimes.add(0);
		}
	}

	public boolean addDeparture(long departure) {
		if (getIsManual()) {
			return false;
		} else if (getIsUnlimited()) {
			departures.add(departure);
			return true;
		}

		if (!timeSegments.isEmpty() && area != null) {
			final long journeyTime = getJourneyTime();
			for (int i = 0; i < tempReturnTimes.size(); i++) {
				if (departure >= tempReturnTimes.getLong(i)) {
					departures.add(departure);
					tempReturnTimes.set(i, area.getRepeatInfinitely() ? Long.MAX_VALUE : departure + journeyTime);
					return true;
				}
			}
		}

		return false;
	}

	public double getTimeAlongRoute(double railProgress) {
		final int index = Utilities.getIndexFromConditionalList(timeSegments, railProgress);
		return index < 0 ? -1 : timeSegments.get(index).getTimeAlongRoute(railProgress);
	}

	public void updateVehicleRidingEntities(long vehicleId, ObjectArrayList<VehicleRidingEntity> vehicleRidingEntities) {
		for (final Vehicle vehicle : vehicles) {
			if (vehicle.getId() == vehicleId) {
				vehicle.updateRidingEntities(vehicleRidingEntities);
				break;
			}
		}
	}

	/** Stop times are offsets from leaving the siding, in the same path coordinates as the vehicle. */
	public record DutyStop(long platformId, int routeIndex, boolean shared, double distance, long arrival, long departure) { }

	public java.util.List<DutyStop> dutyStops() {
		final var result = new java.util.ArrayList<DutyStop>();
		for (var entry : platformTripStopTimes.long2ObjectEntrySet()) {
			for (PlatformStop stop : entry.getValue()) {
				final Trip.StopTime time = stop.time;
				result.add(new DutyStop(entry.getLongKey(), time.trip.routeIndex, stop.shared, stop.distance, time.startTime, time.endTime));
			}
		}
		result.sort(java.util.Comparator.comparingDouble(DutyStop::distance));
		return result;
	}

	public String getDepotName() {
		return area == null ? "" : area.getName();
	}

	public void iterateVehiclesAndRidingEntities(BiConsumer<VehicleExtraData, VehicleRidingEntity> consumer) {
		vehicles.forEach(vehicle -> vehicle.vehicleExtraData.iterateRidingEntities(vehicleRidingEntity -> consumer.accept(vehicle.vehicleExtraData, vehicleRidingEntity)));
	}

	/** Predict from the actual vehicle, not a repeating departure slot. Stop distances
	 * distinguish repeated visits and keep a held train visible until it physically leaves. */
	public void addDutyArrivals(Simulator sim, LongSet platforms, long count, ObjectArrayList<ArrivalResponse> arrivals, TimetableService.Task task) {
		for (Vehicle train : vehicles) {
			if (!train.getIsOnRoute() || train.getDepartureIndex() != TimetableService.PLANNED_DEPARTURE || !Long.toString(train.getId()).equals(task.vehicleId)) continue;
			final Siding path = train.dutyPath == null ? this : train.dutyPath;
			final long now = sim.getCurrentMillis();
			final double progress = train.dutyProgress();
			final long elapsed = train.dutyElapsed();
			for (var iterator = platforms.iterator(); iterator.hasNext();) {
				final long platformId = iterator.nextLong();
				final var stops = path.platformTripStopTimes.get(platformId);
				if (stops == null) continue;
				final Platform platform = sim.platformIdMap.get(platformId);
				if (platform == null) continue;
				int added = 0;
				for (PlatformStop stop : stops) {
					if (progress > stop.distance) continue;
					final Trip.StopTime time = stop.time;
					final Trip trip = time.trip;
					final int index = trip.routeIndex;
					final String number;
					if (task.group != null) {
						if (index >= task.group.numbers.size() || index >= task.group.routeIds.size()
								|| Long.parseLong(task.group.routeIds.get(index)) != trip.route.getId()) continue;
						number = task.group.numbers.get(index);
					} else {
						number = index == 0 ? task.outboundTrainNumber : task.returnTrainNumber;
					}
					final boolean atStop = progress == stop.distance;
					final long arrival = atStop ? now - train.dutyDwell() : now + Math.max(0, time.startTime - elapsed);
					// A held train may have used up its dwell time. Keep the estimate valid until the next cache refresh.
					final long departure = Math.max(atStop ? now + 1000 : now, arrival + time.endTime - time.startTime);
					final long deviation = arrival - time.startTime - task.plannedDepartureAt;
					final ArrivalResponse response = new ArrivalResponse(time.customDestination, arrival, departure, deviation, true,
							train.getDepartureIndex(), time.tripStopIndex, trip.route, platform);
					if (number != null && !number.isBlank()) ((MtrArrivalNumberAccessor) (Object) response).lccmtr$setTrainNumber(number);
					response.setCarDetails(path.getVehicleCars());
					arrivals.add(response);
					if (++added >= count) break;
				}
			}
			return;
		}
	}

	public void getArrivals(long currentMillis, Platform platform, long count, ObjectArrayList<ArrivalResponse> arrivalResponseList) {
		// Legacy fixed sidings may still have a native frequency table, but cannot launch it.
		if (!getIsManual() && usesTimetable()) return;
		final long[] maxArrivalAndCount = {0, 0};
		final ObjectArrayList<ArrivalResponse> tempArrivalResponseList = new ObjectArrayList<>();

		iterateArrivals(currentMillis, platform.getId(), 0, MILLIS_PER_DAY, (trip, tripStopIndex, stopTime, scheduledArrivalTime, scheduledDepartureTime, predicted, deviation, departureIndex, departureOffset) -> {
			if (scheduledArrivalTime + deviation < maxArrivalAndCount[0] || maxArrivalAndCount[1] < count) {
				final ArrivalResponse arrivalResponse = new ArrivalResponse(stopTime.customDestination, scheduledArrivalTime + deviation, scheduledDepartureTime + deviation, deviation, predicted, departureIndex, stopTime.tripStopIndex, trip.route, platform);
				arrivalResponse.setCarDetails(getVehicleCars());
				tempArrivalResponseList.add(arrivalResponse);
				maxArrivalAndCount[0] = Math.max(maxArrivalAndCount[0], scheduledArrivalTime + deviation);
				maxArrivalAndCount[1]++;
			}
		});

		Collections.sort(tempArrivalResponseList);
		for (int i = 0; i < Math.min(tempArrivalResponseList.size(), count); i++) {
			arrivalResponseList.add(tempArrivalResponseList.get(i));
		}
	}

	/**
	 * Gets the departures for the {@link DirectionsFinder}.
	 *
	 * @param currentMillis the current time
	 * @param departures    the map to be written to, using the route ID mapped to the {@link Route} and departures at the last platform
	 */
	public void getDeparturesForDirections(long currentMillis, Long2ObjectOpenHashMap<ObjectObjectImmutablePair<Route, LongArrayList>> departures) {
		getDeparturesAtEndOfRoute(
				currentMillis,
				(route, scheduledDepartureTime, deviation) -> departures.computeIfAbsent(route.getId(), key -> new ObjectObjectImmutablePair<>(route, new LongArrayList())).right().add(scheduledDepartureTime + deviation)
		);
	}

	/**
	 * Gets the departures for the online system map for showing realtime vehicle positions.
	 *
	 * @param currentMillis the current time
	 * @param departures    the map to be written to, using the {@link Route} hex ID mapped to departures at the last platform for deviation
	 */
	public void getDeparturesForMap(long currentMillis, Object2ObjectAVLTreeMap<String, Long2ObjectAVLTreeMap<LongArrayList>> departures) {
		getDeparturesAtEndOfRoute(
				currentMillis,
				(route, scheduledDepartureTime, deviation) -> departures.computeIfAbsent(route.getHexId(), key -> new Long2ObjectAVLTreeMap<>()).computeIfAbsent(deviation, key -> new LongArrayList()).add(scheduledDepartureTime - currentMillis)
		);
	}

	public void getOBAArrivalsAndDeparturesElementsWithTripsUsed(SingleElement<StopWithArrivalsAndDepartures> singleElement, StopWithArrivalsAndDepartures stopWithArrivalsAndDepartures, long currentMillis, Platform platform, int millsBefore, int millisAfter) {
		final ObjectAVLTreeSet<String> addedTripIds = new ObjectAVLTreeSet<>();
		iterateArrivals(currentMillis, platform.getId(), millsBefore, millisAfter, (trip, tripStopIndex, stopTime, scheduledArrivalTime, scheduledDepartureTime, predicted, deviation, departureIndex, departureOffset) -> {
			final String tripId = trip.getTripId(departureIndex, departureOffset);
			stopWithArrivalsAndDepartures.add(ArrivalAndDeparture.create(
					trip,
					tripId,
					platform,
					stopTime,
					transportMode.continuousMovement ? currentMillis + Depot.CONTINUOUS_MOVEMENT_FREQUENCY : scheduledArrivalTime,
					transportMode.continuousMovement ? currentMillis + Depot.CONTINUOUS_MOVEMENT_FREQUENCY : scheduledDepartureTime,
					predicted,
					deviation,
					getOBAOccupancyStatus(predicted),
					getOBAVehicleId(departureIndex),
					getOBAFrequencyElement(currentMillis),
					new TripStatus(
							tripId,
							stopTime,
							"",
							"",
							getOBAOccupancyStatus(predicted),
							predicted,
							currentMillis,
							deviation,
							getOBAVehicleId(departureIndex),
							getOBAFrequencyElement(currentMillis)
					)
			));
			if (!addedTripIds.contains(tripId)) {
				singleElement.addTrip(trip.getOBATripElement(tripId, departureIndex));
				addedTripIds.add(tripId);
			}
		});
		stopWithArrivalsAndDepartures.sort();
	}

	public void getOBATripDetailsWithDataUsed(SingleElement<TripDetails> singleElement, long currentMillis, int tripIndex, int departureIndex, long departureOffset) {
		final Trip trip = Utilities.getElement(trips, tripIndex);
		if (trip != null) {
			trip.getOBATripDetailsWithDataUsed(
					singleElement,
					currentMillis,
					Utilities.getElement(departures, departureIndex, 0L) + departureOffset * getRepeatInterval(MILLIS_PER_DAY),
					departureIndex,
					departureOffset,
					Utilities.getElement(trips, tripIndex + 1),
					Utilities.getElement(trips, tripIndex - 1)
			);
		}
	}

	public TripStatus getOBATripStatus(long currentMillis, Trip.StopTime stopTime, int departureIndex, long departureOffset, String closestStop, String nextStop) {
		final BooleanLongImmutablePair predictedAndDeviation = getPredictedAndDeviation(currentMillis, departureIndex, departureOffset);
		final boolean predicted = predictedAndDeviation.leftBoolean();
		final long deviation = predictedAndDeviation.rightLong();
		return new TripStatus(
				stopTime.trip.getTripId(departureIndex, departureOffset),
				stopTime,
				closestStop,
				nextStop,
				getOBAOccupancyStatus(predicted),
				predicted,
				currentMillis,
				deviation,
				getOBAVehicleId(departureIndex),
				getOBAFrequencyElement(currentMillis)
		);
	}

	@Nullable
	public Frequency getOBAFrequencyElement(long currentMillis) {
		return transportMode.continuousMovement ? new Frequency(currentMillis) : null;
	}

	long getJourneyTime() {
		final TimeSegment lastTimeSegment = Utilities.getElement(timeSegments, -1);
		return lastTimeSegment == null ? 0 : (long) Math.ceil(lastTimeSegment.startTime + lastTimeSegment.startSpeed / lastTimeSegment.acceleration);
	}

	void writePathCache() {
		PathData.writePathCache(pathSidingToMainRoute, data, transportMode);
		PathData.writePathCache(pathMainRouteToSiding, data, transportMode);
	}

	long getRepeatInterval(long defaultAmount) {
		if (area == null) {
			return defaultAmount;
		} else if (transportMode.continuousMovement) {
			return (long) Depot.CONTINUOUS_MOVEMENT_FREQUENCY * area.savedRails.size();
		} else if (area.getRepeatInfinitely()) {
			return Math.round(timeOffsetForRepeating);
		} else if (data instanceof Simulator && !area.getUseRealTime()) {
			return ((Simulator) data).getGameMillisPerDay() * area.getRepeatDepartures();
		} else {
			return defaultAmount;
		}
	}

	/**
	 * Gets the departures at the last platform of each route. Note that departures are different from arrivals; the dwell time at the last platform is included as well.
	 */
	private void getDeparturesAtEndOfRoute(long currentMillis, DepartureConsumer departureConsumer) {
		if (area != null) {
			for (int i = 0; i < area.routes.size(); i++) {
				final Route route = area.routes.get(i);
				final RoutePlatformData routePlatformData = Utilities.getElement(route.getRoutePlatforms(), -1);
				if (routePlatformData == null) {
					continue;
				}

				final long targetRouteId;
				final int targetTripStopIndex;
				final Route nextRoute = Utilities.getElement(area.routes, area.getRepeatInfinitely() && i == area.routes.size() - 1 ? 0 : i + 1);
				final RoutePlatformData nextRoutePlatformData = nextRoute == null ? null : Utilities.getElement(nextRoute.getRoutePlatforms(), 0);
				if (nextRoutePlatformData != null && routePlatformData.platform.getId() == nextRoutePlatformData.platform.getId()) {
					targetRouteId = nextRoute.getId();
					targetTripStopIndex = 0;
				} else {
					targetRouteId = route.getId();
					targetTripStopIndex = route.getRoutePlatforms().size() - 1;
				}

				if (!transportMode.continuousMovement) {
					iterateArrivals(currentMillis, routePlatformData.platform.getId(), 0, MILLIS_PER_DAY, (trip, tripStopIndex, stopTime, scheduledArrivalTime, scheduledDepartureTime, predicted, deviation, departureIndex, departureOffset) -> {
						if (trip.route.getId() == targetRouteId && tripStopIndex == targetTripStopIndex) {
							departureConsumer.accept(route, scheduledDepartureTime, deviation);
						}
					});
				}
			}
		}
	}

	private int matchDeparture() {
		final long repeatInterval = getRepeatInterval(0);
		final long offset = departures.isEmpty() || repeatInterval == 0 ? 0 : (data.getCurrentMillis() - departures.getLong(0)) / repeatInterval * repeatInterval;

		for (int i = 0; i < departures.size(); i++) {
			if ((data instanceof Simulator ? ((Simulator) data).matchMillis(departures.getLong(i) + offset) : 0) == 0) {
				return i;
			}
		}

		return -1;
	}

	/**
	 * Should only be called after a path is generated, whether successful or not.
	 */
	private void finishGeneratingPath(boolean failed) {
		if (failed && area != null) {
			area.sidingPathGenerationFailed();
		}
		if (sidingPathFinderSidingToMainRoute.isEmpty() && sidingPathFinderMainRouteToSiding.isEmpty()) {
			writePathCache();
			generatePathDistancesAndTimeSegments();
			if (area != null) {
				area.finishGeneratingPath(id);
			}
		}
	}

	private BooleanLongImmutablePair getPredictedAndDeviation(long currentMillis, int departureIndex, long departureOffset) {
		final boolean predicted;
		final long deviation;

		if (transportMode.continuousMovement) {
			predicted = true;
			deviation = 0;
		} else {
			final long timeAlongRoute = vehicleTimesAlongRoute.getOrDefault(departureIndex, -1);
			predicted = timeAlongRoute >= 0;
			final long repeatInterval = getRepeatInterval(MILLIS_PER_DAY);
			deviation = predicted ? Utilities.circularDifference(currentMillis - repeatInterval * departureOffset - departures.getLong(getIsManual() ? 0 : departureIndex), timeAlongRoute, repeatInterval) : 0;
		}

		return new BooleanLongImmutablePair(predicted, deviation);
	}

	private void iterateArrivals(long currentMillis, long platformId, long millsBefore, long millisAfter, ArrivalConsumer arrivalConsumer) {
		if (area == null || departures.isEmpty()) {
			return;
		}

		final ObjectArrayList<PlatformStop> tripStopTimes = platformTripStopTimes.get(platformId);
		if (tripStopTimes == null) {
			return;
		}

		final long repeatInterval = getRepeatInterval(MILLIS_PER_DAY);

		tripStopTimes.forEach(stop -> {
			final Trip.StopTime stopTime = stop.time;
			final Trip trip = stopTime.trip;

			if (!area.getRepeatInfinitely() || trip.tripIndexInBlock < trips.size() - 1 || stopTime.tripStopIndex < trip.route.getRoutePlatforms().size() - 1) {
				for (int departureIndex = 0; departureIndex < departures.size(); departureIndex++) {
					final long departure = departures.getLong(departureIndex);
					long departureOffset = (currentMillis - (transportMode.continuousMovement ? 0 : millsBefore) - repeatInterval / 2 - stopTime.endTime - departure) / repeatInterval + 1;
					final BooleanLongImmutablePair predictedAndDeviation = getPredictedAndDeviation(currentMillis, getIsManual() ? -1 : departureIndex, departureOffset);
					final boolean predicted = predictedAndDeviation.leftBoolean();
					final long deviation = predictedAndDeviation.rightLong();

					while (true) {
						final long scheduledArrivalTime;
						final long scheduledDepartureTime;

						if (transportMode.continuousMovement) {
							scheduledArrivalTime = 0;
							scheduledDepartureTime = 0;
						} else {
							final long offsetMillis = repeatInterval * departureOffset;
							scheduledArrivalTime = stopTime.startTime + offsetMillis + departure;
							scheduledDepartureTime = stopTime.endTime + offsetMillis + departure;
						}

						departureOffset++;

						if (scheduledArrivalTime > currentMillis + millisAfter + repeatInterval / 2) {
							break;
						} else if (!transportMode.continuousMovement) {
							final boolean outOfRange = scheduledDepartureTime + deviation < currentMillis - millsBefore || scheduledArrivalTime + deviation > currentMillis + millisAfter;
							final boolean missedDeparture = !predicted && scheduledArrivalTime - stopTime.startTime + MILLIS_PER_SECOND < currentMillis;
							if (outOfRange || missedDeparture) {
								if (getIsManual()) {
									break;
								} else {
									continue;
								}
							}
						}

						arrivalConsumer.accept(trip, stopTime.tripStopIndex, stopTime, scheduledArrivalTime, scheduledDepartureTime, predicted, deviation, getIsManual() ? -1 : departureIndex, departureOffset - 1);

						if (transportMode.continuousMovement || getIsManual()) {
							break;
						}
					}
				}
			}
		});
	}

	private OccupancyStatus getOBAOccupancyStatus(boolean predicted) {
		// TODO
		return predicted ? OccupancyStatus.values()[new Random().nextInt(OccupancyStatus.values().length - 2)] : OccupancyStatus.NO_DATA_AVAILABLE;
	}

	private String getOBAVehicleId(int departureIndex) {
		final ObjectArrayList<String> vehicleIds = new ObjectArrayList<>();
		vehicleCars.forEach(vehicleCar -> {
			final String vehicleId = vehicleCar.getVehicleId();
			final int index = vehicleId.lastIndexOf("_");
			final String trimmedVehicleId = index < 0 ? vehicleId : vehicleId.substring(0, index);
			if (!vehicleIds.contains(trimmedVehicleId)) {
				vehicleIds.add(trimmedVehicleId);
			}
		});
		return vehicleIds.isEmpty() ? "" : String.format("%s_%s", String.join("_", vehicleIds), departureIndex);
	}

	/**
	 * After a path is set, generate the distance and time values. Should only be called during initialization and after a path is generated.
	 */
	private void generatePathDistancesAndTimeSegments() {
		vehicles.removeIf(v -> v.dutyPath == null || !v.getIsOnRoute());
		pathMainRoute.clear();
		trips.clear();
		platformTripStopTimes.clear();
		timeSegments.clear();

		if (pathSidingToMainRoute.isEmpty() || area == null || area.getPath().isEmpty() || !area.getRepeatInfinitely() && pathMainRouteToSiding.isEmpty()) {
			pathSidingToMainRoute.clear();
			pathMainRouteToSiding.clear();
		} else {
			pathMainRoute.addAll(area.getPath());
			final boolean overlappingFromRepeating = SidingPathFinder.overlappingPaths(pathMainRoute, pathMainRoute);
			final double totalVehicleLength = getTotalVehicleLength(vehicleCars);

			if (SidingPathFinder.overlappingPaths(pathSidingToMainRoute, pathMainRoute)) {
				final PathData pathData = pathMainRoute.remove(0);
				if (area.getRepeatInfinitely() && !overlappingFromRepeating) {
					pathMainRoute.add(pathData);
				}
			} else {
				if (area.getRepeatInfinitely() && overlappingFromRepeating) {
					pathSidingToMainRoute.add(pathMainRoute.remove(0));
				}
			}

			if (SidingPathFinder.overlappingPaths(pathMainRoute, pathMainRouteToSiding)) {
				pathMainRouteToSiding.remove(0);
			}

			SidingPathFinder.generatePathDataDistances(pathSidingToMainRoute, 0);
			SidingPathFinder.generatePathDataDistances(pathMainRoute, Utilities.getElement(pathSidingToMainRoute, -1).getEndDistance());
			SidingPathFinder.generatePathDataDistances(pathMainRouteToSiding, Utilities.getElement(pathMainRoute, -1).getEndDistance());

			final ObjectArrayList<PathData> path = new ObjectArrayList<>();
			path.addAll(pathSidingToMainRoute);
			path.addAll(pathMainRoute);
			path.addAll(pathMainRouteToSiding);

			final double totalDistance = Utilities.getElement(path, -1).getEndDistance();
			final DoubleArrayList stoppingDistances = new DoubleArrayList();
			for (final PathData pathData : path) {
				if (pathData.getDwellTime() > 0) {
					stoppingDistances.add(pathData.getEndDistance());
				}
			}

			final ObjectArrayList<RoutePlatformInfo> routePlatformInfoList = new ObjectArrayList<>();
			for (int i = 0; i < area.routes.size(); i++) {
				final Route route = area.routes.get(i);
				route.durations.clear();
				for (int j = 0; j < route.getRoutePlatforms().size(); j++) {
					final long platformId = route.getRoutePlatforms().get(j).platform.getId();
					final boolean shared = j == 0 && !routePlatformInfoList.isEmpty() && Utilities.getElement(routePlatformInfoList, -1).platformId == platformId;
					if (shared) {
						routePlatformInfoList.remove(routePlatformInfoList.size() - 1);
					}
					routePlatformInfoList.add(new RoutePlatformInfo(route, i, platformId, route.getDestination(j), shared));
				}
			}

			double railProgress = (railLength + totalVehicleLength) / 2;
			double nextStoppingDistance = 0;
			double speed = 0;
			double time = 0;
			LongConsumer writeRouteDuration = null;
			int tripStopIndex = 0;
			for (int i = 0; i < path.size(); i++) {
				if (railProgress >= nextStoppingDistance) {
					if (stoppingDistances.isEmpty()) {
						nextStoppingDistance = totalDistance;
					} else {
						nextStoppingDistance = stoppingDistances.removeDouble(0);
					}
				}

				if (i == pathSidingToMainRoute.size()) {
					timeOffsetForRepeating = time; // TODO slight inaccuracy if vehicle length is different from the first platform length
				}

				final PathData pathData = path.get(i);
				final double currentDistance = pathData.getEndDistance();

				while (railProgress < currentDistance) {
					final int speedChange;
					if (nextStoppingDistance - railProgress + 1 < 0.5 * speed * speed / deceleration) {
						// Needs to stop ahead
						speed = Math.max(speed - deceleration, deceleration);
						speedChange = -1;
					} else {
						final double upcomingSlowerSpeed = getUpcomingSlowerSpeed(path, i, railProgress, speed, deceleration);
						if (upcomingSlowerSpeed >= 0 && speed > upcomingSlowerSpeed) {
							// Slower rail ahead
							speed = Math.max(speed - deceleration, upcomingSlowerSpeed);
							speedChange = -1;
						} else {
							// Check current rail speed
							final double railSpeed = pathData.getSpeedLimitMetersPerMillisecond();
							if (railSpeed < speed) {
								speed = Math.max(speed - deceleration, railSpeed);
								speedChange = -1;
							} else if (railSpeed > speed) {
								speed = Math.min(speed + acceleration, railSpeed);
								speedChange = 1;
							} else {
								speedChange = 0;
							}
						}
					}

					if (timeSegments.isEmpty() || Utilities.getElement(timeSegments, -1).speedChange != speedChange) {
						timeSegments.add(new TimeSegment(railProgress, speed, time, speedChange, acceleration, deceleration));
					}

					railProgress = Math.min(railProgress + speed, currentDistance);
					time++;
				}

				if (pathData.getSavedRailBaseId() != 0) {
					final long startTime = Math.round(time);
					time += pathData.getDwellTime();
					final long endTime = Math.round(time);

					while (!routePlatformInfoList.isEmpty()) {
						final RoutePlatformInfo routePlatformInfo = routePlatformInfoList.get(0);

						if (routePlatformInfo.platformId != pathData.getSavedRailBaseId()) {
							break;
						}

						Trip currentTrip = Utilities.getElement(trips, -1);
						if (currentTrip == null || routePlatformInfo.routeIndex != currentTrip.routeIndex) {
							currentTrip = new Trip(routePlatformInfo.route, routePlatformInfo.routeIndex, trips.size(), this);
							tripStopIndex = 0;
							trips.add(currentTrip);
						}
						final Trip.StopTime stop = currentTrip.addStopTime(startTime, endTime, pathData.getSavedRailBaseId(), tripStopIndex, routePlatformInfo.customDestination);
						platformTripStopTimes.computeIfAbsent(pathData.getSavedRailBaseId(), key -> new ObjectArrayList<>()).add(new PlatformStop(stop, currentDistance, routePlatformInfo.shared));

						if (writeRouteDuration != null) {
							writeRouteDuration.accept(startTime);
						}

						writeRouteDuration = newStartTime -> routePlatformInfo.route.durations.add(newStartTime - endTime);
						tripStopIndex++;
						routePlatformInfoList.remove(0);
					}
				} else {
					time += pathData.getDwellTime();
				}

				if (i + 1 < path.size() && pathData.isOppositeRail(path.get(i + 1))) {
					railProgress += totalVehicleLength;
				}
			}

			timeOffsetForRepeating = time - timeOffsetForRepeating;
		}
	}

	public static double getRailLength(double rawRailLength) {
		return Utilities.round(rawRailLength, 3);
	}

	public static ObjectImmutableList<ReaderBase> savePathDataReaderBase(ReaderBase readerBase, String key) {
		final ObjectArrayList<ReaderBase> tempReaders = new ObjectArrayList<>();
		readerBase.iterateReaderArray(key, tempReaders::clear, tempReaders::add);
		return new ObjectImmutableList<>(tempReaders);
	}

	public static double getTotalVehicleLength(ObjectArrayList<VehicleCar> vehicleCars) {
		double totalVehicleLength = 0;
		for (int i = 0; i < vehicleCars.size(); i++) {
			totalVehicleLength += vehicleCars.get(i).getTotalLength(i == 0, i == vehicleCars.size() - 1);
		}
		return totalVehicleLength;
	}

	public static double roundAcceleration(double acceleration) {
		return MtrTuning.roundedAcceleration(acceleration);
	}

	/**
	 * Finds an upcoming slower rail speed given the current position and speed. A new speed is only returned if the vehicle needs to slow down immediately.
	 *
	 * @return the new slower speed or -1 if no change
	 */
	public static double getUpcomingSlowerSpeed(ObjectList<PathData> path, int currentIndex, double railProgress, double currentSpeed, double deceleration) {
		if (!MtrTuning.earlyBraking()) {
			return -1;
		}
		final double stoppingDistance = 0.5 * currentSpeed * currentSpeed / deceleration;
		int index = currentIndex + 1;
		double railSpeed = -1;
		double bestDistance = 0;

		while (true) {
			final PathData pathData = Utilities.getElement(path, index);
			if (pathData == null) {
				return -1;
			}

			final double newRailSpeed = pathData.getSpeedLimitMetersPerMillisecond();
			final double distance = pathData.getStartDistance() - railProgress;
			if (newRailSpeed < currentSpeed && distance >= bestDistance && distance <= 0.5 * (currentSpeed * currentSpeed - newRailSpeed * newRailSpeed) / deceleration) {
				railSpeed = newRailSpeed;
				bestDistance = distance;
			}

			if (pathData.getEndDistance() >= railProgress + stoppingDistance) {
				return railSpeed;
			}

			index++;
		}
	}

	private static class RoutePlatformInfo {

		private final Route route;
		private final int routeIndex;
		private final long platformId;
		private final String customDestination;
		private final boolean shared;

		private RoutePlatformInfo(Route route, int routeIndex, long platformId, @Nullable String customDestination, boolean shared) {
			this.shared = shared;
			this.route = route;
			this.routeIndex = routeIndex;
			this.platformId = platformId;
			this.customDestination = customDestination == null ? "" : customDestination;
		}
	}

	private static class TimeSegment implements ConditionalList {

		private final double startRailProgress;
		private final double startSpeed;
		private final double startTime;
		private final int speedChange;
		private final double acceleration;
		private final double deceleration;

		private TimeSegment(double startRailProgress, double startSpeed, double startTime, int speedChange, double acceleration, double deceleration) {
			this.startRailProgress = startRailProgress;
			this.startSpeed = startSpeed;
			this.startTime = startTime;
			this.speedChange = speedChange;
			this.acceleration = roundAcceleration(acceleration);
			this.deceleration = roundAcceleration(deceleration);
		}

		@Override
		public boolean matchesCondition(double value) {
			return value >= startRailProgress;
		}

		private double getTimeAlongRoute(double railProgress) {
			final double distance = railProgress - startRailProgress;
			if (speedChange == 0) {
				return startTime + distance / startSpeed;
			} else {
				final double totalAcceleration = speedChange * (speedChange > 0 ? acceleration : deceleration);
				final double endSpeedSquared = 2 * totalAcceleration * distance + startSpeed * startSpeed;
				return endSpeedSquared < 0 ? -1 : startTime + (distance == 0 ? 0 : (Math.sqrt(endSpeedSquared) - startSpeed) / totalAcceleration);
			}
		}
	}

	@FunctionalInterface
	private interface ArrivalConsumer {
		void accept(Trip trip, int tripStopIndex, Trip.StopTime stopTime, long scheduledArrivalTime, long scheduledDepartureTime, boolean predicted, long deviation, int departureIndex, long departureOffset);
	}

	@FunctionalInterface
	private interface DepartureConsumer {
		void accept(Route route, long scheduledDepartureTime, long deviation);
	}
}
