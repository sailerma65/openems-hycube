package io.openems.edge.battery.pylontech.us2000C;

import java.io.IOException;
import java.io.StringWriter;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.Map.Entry;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.FormattingStyle;
import com.google.gson.Gson;
import com.google.gson.stream.JsonWriter;

import io.openems.common.worker.AbstractWorker;
import io.openems.edge.battery.pylontech.us2000C.com.PylontechSerialProtocol;
import io.openems.edge.battery.pylontech.us2000C.com.SerialReadWrite;
import io.openems.edge.battery.pylontech.us2000C.com.PylontechSerialProtocol.AlarmInfo;
import io.openems.edge.battery.pylontech.us2000C.com.PylontechSerialProtocol.CMD_DESCRIPTORS;
import io.openems.edge.battery.pylontech.us2000C.com.PylontechSerialProtocol.Frame;
import io.openems.edge.battery.pylontech.us2000C.com.PylontechSerialProtocol.FrameTimeoutException;
import io.openems.edge.battery.pylontech.us2000C.com.PylontechSerialProtocol.ManagementInfo;
import io.openems.edge.battery.pylontech.us2000C.com.PylontechSerialProtocol.ManufacturerInfo;
import io.openems.edge.battery.pylontech.us2000C.com.PylontechSerialProtocol.ModuleValues;
import io.openems.edge.battery.pylontech.us2000C.com.PylontechSerialProtocol.SystemParameters;

class PylontechProtocolWorker extends AbstractWorker{

	private static final long REPOLL_TIME = 30*60000l;

	private static final CMD_DESCRIPTORS[] polledCommands = new CMD_DESCRIPTORS[] { CMD_DESCRIPTORS.CMD_GET_SERIAL_NUMBER, CMD_DESCRIPTORS.CMD_GET_SYSTEM_PARAMETERS, 
			CMD_DESCRIPTORS.CMD_GET_ANALOG_VALUE, CMD_DESCRIPTORS.CMD_GET_MANAGEMENT_INFO, CMD_DESCRIPTORS.CMD_GET_ALARM_INFO };
	
	class InsertedCycle
	{
		int address;
		int cmd;
		byte[] infoBlock;
		
		CompletableFuture<Frame> result;
		
		InsertedCycle( int address, int cmd, byte[] infoBlock )
		{
			this.address = address;
			this.cmd = cmd;
			this.infoBlock = infoBlock;
			this.result = new CompletableFuture<Frame>();
		}
	}
	
	class FrameData
	{
		int address;
		int cmd;
		Frame frame;
		CMD_DESCRIPTORS descriptor;
		
		Object data;
		Type dataType;
		
		FrameData( int _address, int _cmd, Frame _frame )
		{
			address = _address;
			cmd = _cmd;
			frame = _frame;
			descriptor = pylontechAdapter.getDescriptorByCmd(_cmd);
			
			switch( _cmd )
			{
			case PylontechSerialProtocol.CMD_KEY_GET_SERIAL_NUMBER:
				data = pylontechAdapter.parseModuleSerialNumber( frame.info() );
				dataType = String.class;
				break;
			case PylontechSerialProtocol.CMD_KEY_GET_MANUFACTURER_INFO:
				data = pylontechAdapter.parseManufacturerInfo(frame.info());
				dataType = ManufacturerInfo.class;
				
				break;
			case PylontechSerialProtocol.CMD_KEY_GET_SYSTEM_PARAMETERS:
				data = pylontechAdapter.parseSystemParameters(frame.info());
				dataType = SystemParameters.class;
				break;
			case PylontechSerialProtocol.CMD_KEY_GET_ALARM_INFO:
				data = pylontechAdapter.parseAlarm(frame.info(), address );
				dataType = AlarmInfo.class;
				break;
			case PylontechSerialProtocol.CMD_KEY_GET_ANALOG_VALUE:
				data = pylontechAdapter.parseValuesSingle(frame.info());
				dataType = ModuleValues.class;
				
				break;
			case PylontechSerialProtocol.CMD_KEY_GET_MANAGEMENT_INFO:
				data = pylontechAdapter.parseManagementInfo(frame.info());
				dataType = ManagementInfo.class;
				break;
			default:
				dataType = null;
				data = null;
				break;
			}
		}
		
		@SuppressWarnings("unchecked")
		public <TYPE> TYPE getData()
		{
			return ( TYPE )data;
		}
		
		public String getRawData()
		{
			return new String( frame.rawFrame(), StandardCharsets.US_ASCII );
		}
		
		public Type getType()
		{
			return dataType;
		}
	}
	
	enum PYLONTECH_COMM_STATE{
		INACTIVE,
		WAIT_RECEIVE_EMPTY,
		SCAN_DEVICES,
		INITIAL_POLL,
		RUNNING
	}
	
	enum PYLONTECH_POLL_CYCLE{
		INACTIVE(null),
		SCAN_SERIAL_NUMBER( CMD_DESCRIPTORS.CMD_GET_SERIAL_NUMBER ),
		SCAN_SYSTEM_PARAMETERS( CMD_DESCRIPTORS.CMD_GET_SYSTEM_PARAMETERS ),
		RUN_CMD_GET_ALARM_INFO( CMD_DESCRIPTORS.CMD_GET_ALARM_INFO ),
		RUN_ANALOG_VALUES( CMD_DESCRIPTORS.CMD_GET_ANALOG_VALUE ),
		RUN_CMD_GET_MANAGEMENT_INFO( CMD_DESCRIPTORS.CMD_GET_MANAGEMENT_INFO );
		
		CMD_DESCRIPTORS descriptor;
		
		PYLONTECH_POLL_CYCLE( CMD_DESCRIPTORS descriptor )
		{
			this.descriptor = descriptor;
		}
	}
	
	enum PYLONTECH_COMM_DIR{
		REQUEST,
		RESPONSE
	}
	
	static class FrameKey
	{
		private int address;
		private CMD_DESCRIPTORS cmd;

		private FrameKey( int _address, CMD_DESCRIPTORS _descr )
		{
			address = _address;
			cmd = _descr;
		}

		@Override
		public int hashCode() {
			return address + cmd.ordinal() << 8; 
		}

		@Override
		public boolean equals(Object obj) {
			if( obj instanceof FrameKey key )
			{
				return key.address == address && key.cmd == cmd;
			}
			return false;
		}
		
		
	}

	private LinkedList<InsertedCycle> insertedCycles = new LinkedList<>();
	
	private PylontechSerialProtocol pylontechAdapter;

	// sync
	private PYLONTECH_POLL_CYCLE pylontechPollCycle = PYLONTECH_POLL_CYCLE.SCAN_SERIAL_NUMBER;
	private PYLONTECH_POLL_CYCLE pylontechPollCycleLowPrio = PYLONTECH_POLL_CYCLE.RUN_CMD_GET_ALARM_INFO;
	
	private InsertedCycle currentInsertedCycle = null;
	
	private LinkedHashMap<FrameKey, FrameData> receivedFrames = new LinkedHashMap<>();

	private HashMap<FrameKey, FrameData> saveHashMap = new HashMap<>();

	// single thr.
	private int pollAddress;
	private int pollAddressLowPrio;
	
	private int pollMax;
	
	private int deviceCount = 0;
	
	private static final int PY_MAX_DEVICE_CHECK_CYCLES = 2;
	
	private int deviceCheckCycle = 0;
	
	private int[] deviceCheckResults = new int[ PY_MAX_DEVICE_CHECK_CYCLES ];
	
	private long lastDeviceLookup = System.currentTimeMillis();
	
	// single thr.
	private PYLONTECH_COMM_DIR commDirection;
	
	private static final int PY_MAX_POLL_ERRORS = 4;

	// single thr.
	private int pollErrorCount = 0;

	private PYLONTECH_COMM_STATE commState = PYLONTECH_COMM_STATE.INACTIVE;
	
	private int initialTimeout;
	
	private boolean activated = false;

	private volatile boolean communicationError;
	
	private SerialReadWrite serialConnection;
	
	private int waitFailCountDown = 0;
	
	private final Logger log = LoggerFactory.getLogger(PylontechProtocolWorker.class);

	private int m_cycleTime = 100;

	private boolean continuePolling = false;

	private boolean m_debugMode = false;

	private boolean wattCycleMode = true;

	void setSerialInterface( SerialReadWrite _connection )
	{
		serialConnection = _connection;
		pylontechAdapter = new PylontechSerialProtocol(serialConnection);
		pylontechAdapter.setWattCycleMode( wattCycleMode );
	}
	
	@Override
	public void activate(String _name, boolean _initiallyTriggerNextRun) {
		
		super.activate(_name, _initiallyTriggerNextRun);
		
		synchronized( this )
		{
		  activated = true;
		}
	}
	
	

	@Override
	public void deactivate() {
		synchronized( this )
		{
		  activated = false;
		  commState = PYLONTECH_COMM_STATE.INACTIVE;
		}
		super.deactivate();
	}

	public synchronized boolean isActivated()
	{
		return activated;
	}
	
	public synchronized boolean isRunning()
	{
		return isActivated() && commState == PYLONTECH_COMM_STATE.RUNNING;
	}
	
	public synchronized void startCommunication()
	{
		pylontechAdapter.startWork();
		
		communicationError = false;
		
		deviceCheckCycle = 0;
		
		commState = PYLONTECH_COMM_STATE.WAIT_RECEIVE_EMPTY;
		
		initialTimeout = 20;
		
		commDirection = PYLONTECH_COMM_DIR.REQUEST;
		
		pollAddress = pollAddressLowPrio = PylontechUS2000CBatteryImpl.PY_START_ADDRESS;
		
		pylontechPollCycleLowPrio = PYLONTECH_POLL_CYCLE.RUN_CMD_GET_ALARM_INFO;
		
		pollMax = PylontechUS2000CBatteryImpl.PY_START_ADDRESS + PylontechUS2000CBatteryImpl.PY_MAX_DEVICES;
		
		log.info("start communication");
		
		startNextCycle();
	}
	
	private int getNextLowPrioPollAddress()
	{
		return pollAddressLowPrio;
	}
	
	private PYLONTECH_POLL_CYCLE getNextLowPrioPollCycle()
	{
		return pylontechPollCycleLowPrio;
	}
	
	private boolean nextAndLowPrioDone()
	{
		pollAddressLowPrio++;
		
		if( pollAddressLowPrio >= pollMax )
		{
			pollAddressLowPrio = PylontechUS2000CBatteryImpl.PY_START_ADDRESS;
			
			pylontechPollCycleLowPrio = ( pylontechPollCycleLowPrio == PYLONTECH_POLL_CYCLE.RUN_CMD_GET_ALARM_INFO ) ? 
					PYLONTECH_POLL_CYCLE.RUN_CMD_GET_MANAGEMENT_INFO : PYLONTECH_POLL_CYCLE.RUN_CMD_GET_ALARM_INFO;
			
			return ( pylontechPollCycleLowPrio == PYLONTECH_POLL_CYCLE.RUN_CMD_GET_ALARM_INFO );
		}
		return false;
	}
	
	public synchronized void startNextCycle()
	{
		if( pylontechPollCycle == PYLONTECH_POLL_CYCLE.INACTIVE  && commState == PYLONTECH_COMM_STATE.RUNNING )
		{
			if( m_debugMode )
			{
				log.info( "starting next cycle..." );
			}

			pylontechPollCycle = PYLONTECH_POLL_CYCLE.RUN_ANALOG_VALUES;
			pollAddress = PylontechUS2000CBatteryImpl.PY_START_ADDRESS;
		}
		else if( commState == PYLONTECH_COMM_STATE.WAIT_RECEIVE_EMPTY )
		{
			pylontechPollCycle = PYLONTECH_POLL_CYCLE.SCAN_SERIAL_NUMBER;
			pollAddress = PylontechUS2000CBatteryImpl.PY_START_ADDRESS;
		}
		else
		{
			continuePolling = true;

			if( m_debugMode )
			{
				log.info( "cycle is still running, continue polling..." );
			}
		}
	}
	
	private boolean checkDeviceCount()
	{
		int compare = deviceCheckResults[ 0 ];
		for( int i = 1; i < deviceCheckCycle; i++ )
		{
			if( deviceCheckResults[ i ] != compare )
			{
				return false;
			}
		}

		deviceCount = compare;
		
		pollMax = PylontechUS2000CBatteryImpl.PY_START_ADDRESS + deviceCount;
		
		return true;
	}
	
	@Override
	protected void forever() throws Throwable {
		if( waitFailCountDown > 0 && --waitFailCountDown > 0 )
		{
			return;
		}
		
		if( !serialConnection.isStarted() )
			return;
		
		PYLONTECH_POLL_CYCLE currentPollCycle;
		
		synchronized( this )
		{
			if( commState == PYLONTECH_COMM_STATE.WAIT_RECEIVE_EMPTY )
			{
				if( --initialTimeout <= 0 )
				{
					commState = PYLONTECH_COMM_STATE.SCAN_DEVICES;
				}
				return;
			}
			
			if( currentInsertedCycle == null && !insertedCycles.isEmpty() && commDirection == PYLONTECH_COMM_DIR.REQUEST )
			{
				currentInsertedCycle = insertedCycles.removeFirst();
			}
			else if( pylontechPollCycle == PYLONTECH_POLL_CYCLE.INACTIVE )
			{
				return;
			}

		    currentPollCycle = pylontechPollCycle;
		}
		
		PYLONTECH_POLL_CYCLE nextPollCycle = null;
		
		if( commDirection == PYLONTECH_COMM_DIR.REQUEST )
		{
			pylontechAdapter.clearReceiveBuffer();
			
			if( currentInsertedCycle != null )
			{
				if( m_debugMode )
				{
					log.info( "Sending inserted command 0x" + Integer.toHexString( currentInsertedCycle.cmd ) + " to address " + currentInsertedCycle.address );
				}
				pylontechAdapter.sendCmdRaw( currentInsertedCycle.address, currentInsertedCycle.cmd, currentInsertedCycle.infoBlock );
			}
			else
			{
				if( m_debugMode )
				{
					log.info( "Sending cyclic command " + currentPollCycle.descriptor.getQueryName() + " to address " + pollAddress );
				}
				pylontechAdapter.sendCmdWithAddressInfo( pollAddress, currentPollCycle.descriptor );
			}
			commDirection = PYLONTECH_COMM_DIR.RESPONSE;
		}
		else
		{
			try
			{
				Frame receivedFrame = pylontechAdapter.receiveOrWait();
				
				if( receivedFrame != null )
				{
					if( currentInsertedCycle != null )
					{
						synchronized( this )
						{
							currentInsertedCycle.result.complete( receivedFrame );
							
							currentInsertedCycle = null;
						}						
					}
					else
					{
						FrameKey key = new FrameKey( pollAddress, currentPollCycle.descriptor );
						FrameData data = new FrameData(pollAddress, currentPollCycle.descriptor.getCmd(), receivedFrame );
						
						if( m_debugMode )
						{
							log.info( "Received frame type " + data.descriptor.getQueryName() + ", addr " + receivedFrame.address() );
						}
						
						synchronized (receivedFrames ) {
							receivedFrames.put(key, data);
						}
						
						synchronized( saveHashMap ) {
							saveHashMap.put(key, data);
						}
						
						switch( currentPollCycle )
						{
						case SCAN_SERIAL_NUMBER:
			        		String parsedSerialNumber = pylontechAdapter.parseModuleSerialNumber(receivedFrame.info());
			        		
			        		boolean nullString = isNullString(parsedSerialNumber);
			        		
							if( commState == PYLONTECH_COMM_STATE.RUNNING && pollAddress == pollMax && !nullString )
							{
								// device with address pollMax answered -> need to start initial polling
								// cyclic polling after REPOLL_TIME detected a device -> do complete initial polling
								log.info( "Device lookup cycle: device %d responded. Starting initial polling...".formatted(pollMax));
								
								startCommunication();
								
								return;
							}
							else if( commState == PYLONTECH_COMM_STATE.SCAN_DEVICES )
					        {
					        	if( pollAddress < pollMax && !nullString )
					        	{
					        		// ok, poll next device at next cycle
						        	pollAddress++;
					        		break;
					        	}
					        	else if( deviceCheckCycle < PY_MAX_DEVICE_CHECK_CYCLES )
					        	{
					        		// save result
									deviceCheckResults[ deviceCheckCycle ] = pollAddress - PylontechUS2000CBatteryImpl.PY_START_ADDRESS;
									deviceCheckCycle++;
					        		nextPollCycle = PYLONTECH_POLL_CYCLE.SCAN_SERIAL_NUMBER;
					        		pollAddress = PylontechUS2000CBatteryImpl.PY_START_ADDRESS;
					        		break;
					        	}
					        	else if( !checkDeviceCount() )
					        	{
				        			throw new IOException("Error in device count detection");
					        	}
					        }
					        nextPollCycle = PYLONTECH_POLL_CYCLE.SCAN_SYSTEM_PARAMETERS;
					        pollAddress = pollAddressLowPrio = PylontechUS2000CBatteryImpl.PY_START_ADDRESS;
					        //m_valueCycles = PY_VALUE_CYCLES;
					        pollErrorCount = 0;
					        break;
						case SCAN_SYSTEM_PARAMETERS:
							// read values
							
							pollAddress++;
	
							if( pollAddress >= pollMax )
							{
								pollAddress = PylontechUS2000CBatteryImpl.PY_START_ADDRESS;
								nextPollCycle = PYLONTECH_POLL_CYCLE.RUN_ANALOG_VALUES;
								commState = PYLONTECH_COMM_STATE.INITIAL_POLL;
							}
					        break;
						case RUN_ANALOG_VALUES:
							// read values
							
							pollAddress++;
	
							if( pollAddress >= pollMax )
							{
								pollAddress = getNextLowPrioPollAddress();
								nextPollCycle = getNextLowPrioPollCycle(); // TODO
							}
					        break;
						case RUN_CMD_GET_ALARM_INFO:
						case RUN_CMD_GET_MANAGEMENT_INFO:
							// read values
						
							boolean lowPrioDone = nextAndLowPrioDone();
							
							synchronized( this )
							{
								if( commState == PYLONTECH_COMM_STATE.INITIAL_POLL )
								{

									pollAddress = getNextLowPrioPollAddress();
									nextPollCycle = getNextLowPrioPollCycle(); // TODO
								}
								else if( continuePolling )
								{
									continuePolling = false;
									nextPollCycle = PYLONTECH_POLL_CYCLE.RUN_ANALOG_VALUES;
									pollAddress = PylontechUS2000CBatteryImpl.PY_START_ADDRESS;

									break;
								}
								else
								{
									nextPollCycle = PYLONTECH_POLL_CYCLE.INACTIVE;
								}
							}
							
							if( lowPrioDone )
							{
								
								if( commState == PYLONTECH_COMM_STATE.RUNNING && System.currentTimeMillis() - lastDeviceLookup > REPOLL_TIME )
								{
									// try to poll the next device
								    nextPollCycle = PYLONTECH_POLL_CYCLE.SCAN_SERIAL_NUMBER;
								    
								    log.info( "Start device lookup cycle at address %d...".formatted(pollMax));
								    
								    lastDeviceLookup = System.currentTimeMillis();
								    
								    pollAddress = pollMax; 
								}
								else
								{
								    //m_valueCycles = PY_VALUE_CYCLES;
								    pollErrorCount = 0;
								
									log.info( "goto state RUNNING");

									commState = PYLONTECH_COMM_STATE.RUNNING;
								}
							}	
					        break;
						case INACTIVE:
						default:
							break;
							
						}
					}
					commDirection = PYLONTECH_COMM_DIR.REQUEST;
				}
			}
			catch( FrameTimeoutException fex )
			{
				if( currentInsertedCycle != null )
				{
					synchronized( this )
					{
						currentInsertedCycle.result.completeExceptionally(fex);
						
						currentInsertedCycle = null;
					}						
				}
				else if( commState == PYLONTECH_COMM_STATE.SCAN_DEVICES )
				{
					nextPollCycle = checkEndOfInit();

					if( nextPollCycle == null )
					{
						log.error( "checkDeviceCount() failed after FrameTimeoutException in state " + currentPollCycle, fex );
						
						nextPollCycle = checkErrorCount( nextPollCycle, currentPollCycle, fex );						
					}
				}
				else if( commState == PYLONTECH_COMM_STATE.RUNNING && pollAddress == pollMax )
				{
				    log.info( "Device lookup cycle: no answer from device %d. Continue normal polling".formatted(pollMax));
				    
					// did not get response from device [pollMax]
	        		nextPollCycle = PYLONTECH_POLL_CYCLE.RUN_ANALOG_VALUES;
	        		pollAddress = PylontechUS2000CBatteryImpl.PY_START_ADDRESS;
				}
				commDirection = PYLONTECH_COMM_DIR.REQUEST;
			}
			catch( RuntimeException ex )
			{
				log.info( ex.getClass().getSimpleName() + " in state " + currentPollCycle, ex );

				commDirection = PYLONTECH_COMM_DIR.REQUEST;

				// pause for 4 thread cycles
				waitFailCountDown = 4;
			}
			catch( IOException ex )
			{
				log.error( ex.getClass().getSimpleName() + " in state " + currentPollCycle, ex );
				
				nextPollCycle = checkErrorCount( nextPollCycle, currentPollCycle, ex );

				commDirection = PYLONTECH_COMM_DIR.REQUEST;
			}
		}
		
		if( nextPollCycle != null )
		{
			synchronized (this) {
				pylontechPollCycle = nextPollCycle;
			}
		}
	}

	private PYLONTECH_POLL_CYCLE checkEndOfInit()
	{
		PYLONTECH_POLL_CYCLE nextPollCycle = null;
		
		if( deviceCheckCycle < PY_MAX_DEVICE_CHECK_CYCLES )
		{
			deviceCheckResults[ deviceCheckCycle ] = pollAddress - PylontechUS2000CBatteryImpl.PY_START_ADDRESS;
			deviceCheckCycle++;
    		nextPollCycle = PYLONTECH_POLL_CYCLE.SCAN_SERIAL_NUMBER;
    		pollAddress = pollAddressLowPrio = PylontechUS2000CBatteryImpl.PY_START_ADDRESS;
    		
    		if( deviceCheckCycle == PY_MAX_DEVICE_CHECK_CYCLES &&  checkDeviceCount() )
			{
		        nextPollCycle = PYLONTECH_POLL_CYCLE.SCAN_SYSTEM_PARAMETERS;
		        pollErrorCount = 0;
    		}
		}
		return nextPollCycle;
	}

	private boolean isNullString( String i_str )
	{
		for( int i = 0; i < i_str.length(); i++ )
		{
			if( i_str.charAt(i) != '0' )
			{
				return false;
			}
		}
		return true;
	}
	
	private PYLONTECH_POLL_CYCLE checkErrorCount( PYLONTECH_POLL_CYCLE i_nextPollCycle, PYLONTECH_POLL_CYCLE i_currentPollCycle,Exception ex )
	{
		PYLONTECH_POLL_CYCLE result = i_nextPollCycle;
		
		if( pollErrorCount < PY_MAX_POLL_ERRORS )
		{
			pollErrorCount++;
		}
		else
		{
			pollErrorCount = 0;
			
			communicationError = true;
			
			serialConnection.handleError("poll error", ex );
			
			commDirection = PYLONTECH_COMM_DIR.REQUEST;

			return PYLONTECH_POLL_CYCLE.INACTIVE;
		}
		switch( i_currentPollCycle )
		{
		case SCAN_SERIAL_NUMBER:
			pollAddress = pollAddressLowPrio = PylontechUS2000CBatteryImpl.PY_START_ADDRESS;
			return PYLONTECH_POLL_CYCLE.SCAN_SERIAL_NUMBER;
		default:
			break;
		}
		commDirection = PYLONTECH_COMM_DIR.REQUEST;
		
		return result;
	}
	
	public boolean hasCommunicationError()
	{
		return communicationError;
	}
	
	public void quitCommunicationERror()
	{
		communicationError = false;
	}
	
	public void setDebugMode( boolean i_debug )
	{
		m_debugMode = i_debug;
	}
	
	@Override
	public void activate(String name) {
		
		super.activate(name);
	}

	@Override
	protected int getCycleTime() {
		return m_cycleTime;
	}
	
	public int getDeviceCount()
	{
		return deviceCount;
	}
	
	public FrameData getNextFrame()
	{
		synchronized( receivedFrames )
		{
			if( receivedFrames.isEmpty() )
			{
				return null;
			}
		
			Entry<FrameKey, FrameData> entry = receivedFrames.firstEntry();
		
			FrameKey receivedKey = entry.getKey();

			receivedFrames.remove(receivedKey);

			return entry.getValue();
		}
	}
	
	private CMD_DESCRIPTORS getPolledCmdDescriptor( int cmd )
	{
		for( CMD_DESCRIPTORS descr : polledCommands )
		{
			if( descr.getCmd() == cmd )
			{
				return descr;
			}
		}
		return null;
	}
	
	private Object getSavedDataObject( CMD_DESCRIPTORS descr, int address )
	{
		if( descr != null )
		{
			synchronized( saveHashMap )
			{
				FrameKey key = new FrameKey( address, descr );
			
		
				FrameData frameData = saveHashMap.get(key);
			
				if( frameData != null )
				{
					return frameData.data;
				}
			}
		}
		return null;
	}
	
	private String getSavedRawObject( CMD_DESCRIPTORS descr, int address )
	{
		if( descr != null )
		{
			synchronized( saveHashMap )
			{
				FrameKey key = new FrameKey( address, descr );
			
		
				FrameData frameData = saveHashMap.get(key);
			
				if( frameData != null )
				{
					return new String( frameData.frame.rawFrame(), StandardCharsets.US_ASCII );
				}
			}
		}
		return null;
	}
	

	public String getJsonData( CMD_DESCRIPTORS descr, int address )
	{
			Object dataObj;
			
			if( descr != null )
			{
				if( address == -1 )
				{
					HashMap<Integer, Object> resultMap = new HashMap<Integer, Object>();
	
					dataObj = resultMap;
	
					for( int i = 0; i < deviceCount ; i++ )
					{
						Object result = null;
	
						result = getSavedDataObject( descr, PylontechUS2000CBatteryImpl.PY_START_ADDRESS + i );
						
						if( result != null )
						{
							resultMap.put( ( i + PylontechUS2000CBatteryImpl.PY_START_ADDRESS ), result );
						}
					}
				}
				else
				{
					dataObj = getSavedDataObject(descr, address);
				}
				
				if( dataObj == null && address != -1 && descr.isParseable() )
				{
					try
					{
						dataObj = requestData(address, descr.getCmd(), null ).getData();
					}
					catch( Exception ex )
					{
						log.error(ex.getMessage());
					}
				}
				
				if( dataObj != null )
				{
					Gson gson = new Gson();
					
					StringWriter swr = new StringWriter();
					
					JsonWriter jwr = new JsonWriter( swr );
					
					jwr.setFormattingStyle(FormattingStyle.PRETTY);
					
					jwr.setIndent("  ");
					
					gson.toJson( dataObj, dataObj.getClass(), jwr );
					
					return swr.toString();
				}
			}		
			return "Error!";
	}

	public String getRawData( int cmd, int address, byte[] infoBlock )
	{
			CMD_DESCRIPTORS descr = getPolledCmdDescriptor(cmd);
			
			if( descr != null )
			{
				StringBuffer resultStr = new StringBuffer();
				
				if( address == -1 )
				{
					for( int i = 0; i < deviceCount ; i++ )
					{
						if( !resultStr.isEmpty() )
						{
							resultStr.append("\n");
						}
						
						String rawData = getSavedRawObject( descr, PylontechUS2000CBatteryImpl.PY_START_ADDRESS + i );
						
						if( rawData != null )
						{
							resultStr.append(rawData);
						}
					}
				}
				else
				{
					String rawData = getSavedRawObject(descr, address);
					
					if( rawData != null )
					{
						resultStr.append(rawData);
					}
				}
				return resultStr.toString();
		}
		else if( address != -1 )
		{
			try
			{
				return requestData(address, cmd, infoBlock ).getRawData();
			}
			catch( Exception ex )
			{
				log.error(ex.getMessage());
			}
		}
		
		return "Error!";
	}
	
	private FrameData requestData( int address, int cmd, byte[] infoBlock ) 
	{
		InsertedCycle insertedCycle = new InsertedCycle( address, cmd, infoBlock );

		synchronized( this )
		{
			insertedCycles.add(insertedCycle);
		}

		Frame frame;
		try
		{
			frame = insertedCycle.result.get( 5, TimeUnit.SECONDS );
		}
		catch( Exception ex )
		{
			frame = null;
		}
		
		return new FrameData( address, cmd, frame );
	}

	public void setWattCycleMode(boolean _wattCycleMode) 
	{
		wattCycleMode = _wattCycleMode;
		
		if( pylontechAdapter != null )
		{
			pylontechAdapter.setWattCycleMode(_wattCycleMode);
		}
		
		
	}
}